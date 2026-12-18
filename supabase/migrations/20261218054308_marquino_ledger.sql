create schema marquino_private;
revoke all on schema marquino_private from public, anon, authenticated;
grant usage on schema marquino_private to authenticated;

create table marquino_private.members (
    user_id uuid primary key references auth.users(id) on delete cascade,
    role text not null check (role in ('owner', 'cashier')),
    active boolean not null default true
);

create table marquino_private.sync_clock (
    singleton boolean primary key default true check (singleton),
    revision bigint not null default 0
);
insert into marquino_private.sync_clock default values;

create table marquino_private.entries (
    id uuid primary key,
    revision bigint not null unique,
    kind text not null check (kind in ('product', 'stock', 'sale', 'expense', 'refund')),
    body jsonb not null,
    event_time bigint not null,
    actor uuid not null
);

create index product_entry_lookup on marquino_private.entries ((body ->> 'product_id')) where kind = 'product';
create unique index one_refund_per_sale on marquino_private.entries ((body ->> 'sale_id')) where kind = 'refund';

alter table marquino_private.members enable row level security;
alter table marquino_private.sync_clock enable row level security;
alter table marquino_private.entries enable row level security;

create function marquino_private.active_role() returns text
language sql stable security definer set search_path = ''
as $$
    select m.role from marquino_private.members as m where m.user_id = auth.uid() and m.active;
$$;

create function marquino_private.push(event_id uuid, event_kind text, event_body jsonb, event_time bigint)
returns bigint language plpgsql security definer set search_path = ''
as $$
declare
    actor_id uuid := auth.uid();
    actor_role text := marquino_private.active_role();
    existing marquino_private.entries%rowtype;
    next_revision bigint;
    saved_body jsonb;
    target_id uuid;
    register_name text;
    sold_products uuid[] := '{}';
    version_id uuid;
    product_body jsonb;
    line_body jsonb;
    sale_lines jsonb := '[]';
    units integer;
    sale_total bigint := 0;
    cash_amount bigint;
    price bigint;
    cost bigint;
    sale_id uuid;
begin
    if actor_role is null or (actor_role = 'cashier' and event_kind is distinct from 'sale') then
        raise exception 'This account is not allowed to submit this change.' using errcode = '42501';
    end if;
    if event_id is null or event_kind is null or event_time is null
        or event_time not between 946684800000 and 4102444800000
        or coalesce(jsonb_typeof(event_body), '') <> 'object' or octet_length(event_body::text) > 65536 then
        raise exception 'Invalid POS record.' using errcode = '22023';
    end if;

    -- Serialize new revisions so a reader can advance its cursor without missing a late commit.
    select c.revision into next_revision from marquino_private.sync_clock as c where c.singleton for update;
    select * into existing from marquino_private.entries as e where e.id = event_id;
    if found then
        if existing.actor <> actor_id or existing.kind <> event_kind then
            raise exception 'A different record already uses this identifier.' using errcode = '22023';
        end if;
        return existing.revision;
    end if;

    register_name := trim(coalesce(event_body ->> 'register', ''));
    if event_kind in ('sale', 'expense', 'refund') and char_length(register_name) not between 1 and 64 then
        raise exception 'Invalid register identifier.' using errcode = '22023';
    end if;

    case event_kind
        when 'product' then
            target_id := (event_body ->> 'product_id')::uuid;
            price := (event_body ->> 'price')::bigint;
            cost := (event_body ->> 'cost')::bigint;
            if target_id is null or price is null or cost is null
                or price not between 1 and 999999999 or cost not between 0 and 999999999
                or char_length(trim(coalesce(event_body ->> 'name', ''))) not between 1 and 80
                or char_length(coalesce(event_body ->> 'category', '')) > 40 then
                raise exception 'Invalid product name or prices.' using errcode = '22023';
            end if;
            saved_body := jsonb_build_object('product_id', target_id, 'name', trim(event_body ->> 'name'),
                'category', trim(coalesce(event_body ->> 'category', '')), 'price', price, 'cost', cost);
        when 'stock' then
            target_id := (event_body ->> 'product_id')::uuid;
            units := (event_body ->> 'delta')::integer;
            if units is null or units = 0 or units not between -100000 and 100000
                or char_length(trim(coalesce(event_body ->> 'reason', ''))) not between 1 and 80
                or not exists (select 1 from marquino_private.entries as e
                    where e.kind = 'product' and e.body ->> 'product_id' = target_id::text) then
                raise exception 'Invalid stock adjustment.' using errcode = '22023';
            end if;
            saved_body := jsonb_build_object('product_id', target_id, 'delta', units, 'reason', trim(event_body ->> 'reason'));
        when 'sale' then
            if coalesce(jsonb_typeof(event_body -> 'lines'), '') <> 'array' then
                raise exception 'A sale needs product lines.' using errcode = '22023';
            end if;
            if jsonb_array_length(event_body -> 'lines') not between 1 and 100 then
                raise exception 'A sale needs 1 to 100 product lines.' using errcode = '22023';
            end if;
            for line_body in select value from jsonb_array_elements(event_body -> 'lines') loop
                target_id := (line_body ->> 'product_id')::uuid;
                version_id := (line_body ->> 'price_version')::uuid;
                units := (line_body ->> 'quantity')::integer;
                select e.body into product_body from marquino_private.entries as e
                    where e.id = version_id and e.kind = 'product' and e.body ->> 'product_id' = target_id::text;
                if not found or units is null or units not between 1 and 10000 or target_id = any(sold_products) then
                    raise exception 'Invalid product or quantity on this sale.' using errcode = '22023';
                end if;
                sold_products := array_append(sold_products, target_id);
                price := (product_body ->> 'price')::bigint;
                if (line_body ->> 'price')::bigint is distinct from price then
                    raise exception 'The sale price does not match the saved product version.' using errcode = '22023';
                end if;
                sale_total := sale_total + price * units;
                sale_lines := sale_lines || jsonb_build_array(jsonb_build_object('product_id', target_id,
                    'price_version', version_id, 'name', product_body ->> 'name', 'price', price,
                    'cost', (product_body ->> 'cost')::bigint, 'quantity', units));
            end loop;
            cash_amount := (event_body ->> 'cash')::bigint;
            if cash_amount is null or cash_amount < sale_total or cash_amount > 999999999 then
                raise exception 'Cash received must cover the total.' using errcode = '22023';
            end if;
            saved_body := jsonb_build_object('lines', sale_lines, 'cash', cash_amount, 'register', register_name);
        when 'expense' then
            cash_amount := (event_body ->> 'amount')::bigint;
            if cash_amount is null or cash_amount not between 1 and 999999999
                or coalesce(jsonb_typeof(event_body -> 'from_drawer'), '') <> 'boolean'
                or char_length(trim(coalesce(event_body ->> 'category', ''))) not between 1 and 40
                or char_length(coalesce(event_body ->> 'note', '')) > 160 then
                raise exception 'Invalid expense category or amount.' using errcode = '22023';
            end if;
            saved_body := jsonb_build_object('category', trim(event_body ->> 'category'),
                'note', trim(coalesce(event_body ->> 'note', '')), 'amount', cash_amount,
                'from_drawer', event_body -> 'from_drawer', 'register', register_name);
        when 'refund' then
            sale_id := (event_body ->> 'sale_id')::uuid;
            if coalesce(jsonb_typeof(event_body -> 'restock'), '') <> 'boolean'
                or not exists (select 1 from marquino_private.entries as e where e.id = sale_id and e.kind = 'sale') then
                raise exception 'Invalid purchase slip for refund.' using errcode = '22023';
            end if;
            if exists (select 1 from marquino_private.entries as e where e.kind = 'refund' and e.body ->> 'sale_id' = sale_id::text) then
                raise exception 'This sale is already refunded.';
            end if;
            saved_body := jsonb_build_object('sale_id', sale_id, 'restock', event_body -> 'restock', 'register', register_name);
        else
            raise exception 'Unknown POS record type.' using errcode = '22023';
    end case;

    next_revision := next_revision + 1;
    update marquino_private.sync_clock set revision = next_revision where singleton;
    insert into marquino_private.entries (id, revision, kind, body, event_time, actor)
        values (event_id, next_revision, event_kind, saved_body, event_time, actor_id);
    return next_revision;
end;
$$;

create function marquino_private.pull(after_revision bigint) returns jsonb
language plpgsql stable security definer set search_path = ''
as $$
declare
    actor_role text := marquino_private.active_role();
    result jsonb;
begin
    if actor_role is null then
        raise exception 'This account has no access to Marquino POS.' using errcode = '42501';
    end if;
    select coalesce(jsonb_agg(jsonb_build_object(
        'id', e.id, 'revision', e.revision, 'time', e.event_time,
        'kind', case when actor_role = 'cashier' and e.kind = 'expense' then 'hidden' else e.kind end,
        'body', case
            when actor_role = 'owner' then e.body
            when e.kind = 'expense' then '{}'::jsonb
            when e.kind = 'product' then e.body - 'cost'
            when e.kind = 'sale' then jsonb_set(e.body, '{lines}', (
                select jsonb_agg(item.value - 'cost' order by item.position)
                from jsonb_array_elements(e.body -> 'lines') with ordinality as item(value, position)
            ))
            else e.body
        end
    ) order by e.revision), '[]'::jsonb) into result
    from (
        select * from marquino_private.entries as entries
        where entries.revision > greatest(coalesce(after_revision, 0), 0) order by entries.revision limit 200
    ) as e;
    return result;
end;
$$;

create function public.pos_role() returns text language sql stable set search_path = ''
as $$ select marquino_private.active_role(); $$;

create function public.pos_push(event_id uuid, event_kind text, event_body jsonb, event_time bigint)
returns bigint language sql set search_path = ''
as $$ select marquino_private.push(event_id, event_kind, event_body, event_time); $$;

create function public.pos_pull(after_revision bigint) returns jsonb language sql stable set search_path = ''
as $$ select marquino_private.pull(after_revision); $$;

revoke execute on function marquino_private.active_role(), marquino_private.push(uuid, text, jsonb, bigint),
    marquino_private.pull(bigint), public.pos_role(), public.pos_push(uuid, text, jsonb, bigint), public.pos_pull(bigint)
    from public, anon, authenticated;

grant execute on function marquino_private.active_role(), marquino_private.push(uuid, text, jsonb, bigint),
    marquino_private.pull(bigint), public.pos_role(), public.pos_push(uuid, text, jsonb, bigint), public.pos_pull(bigint)
    to authenticated;
