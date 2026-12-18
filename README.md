# Marquino Electronics POS

Private Android cash register for one Marquino Electronics branch. The phone and tablet both run checkout, save transactions locally, and exchange updates through the same Supabase project.

## Try the local demo

Open this folder in Android Studio with JDK 17 and Android SDK 35. Run the `app` debug configuration on Android 8.0 or newer. A debug build with blank Supabase settings opens a local demo. Add a product under **Stock**, record its opening quantity, and tap the product in **Checkout** to make a cash sale. The demo uses a separate local database.

On Windows, run this command from the project folder to build the app and run the ledger tests.

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

The debug APK is `app/build/outputs/apk/debug/app-debug.apk`.

## Connect both registers to Supabase

1. The `marquino-pos-dev` project already has `supabase/migrations/20261218054308_marquino_ledger.sql` applied. For a fresh Supabase project, apply this migration once to create the private ledger and authenticated sync functions.
2. In Supabase Authentication, create or invite each staff account. Add each account’s user UUID to `marquino_private.members` through the SQL Editor. Assign `owner` for catalog, expenses, refunds, and reports, or `cashier` for checkout and purchase slips.

   ```sql
   insert into marquino_private.members (user_id, role)
   values ('00000000-0000-0000-0000-000000000000', 'owner');
   ```

3. Add the project URL and Android-safe publishable key to the ignored `local.properties` file. Preserve any existing `sdk.dir` entry.

   ```properties
   MARQUINO_SUPABASE_URL=https://fxrbyxwbweldfsbrnvnx.supabase.co
   MARQUINO_SUPABASE_PUBLISHABLE_KEY=sb_publishable_replace_with_project_key
   ```

4. Rebuild, install on both registers, and sign in on each while connected. Use **Sync now** to upload pending records and retrieve the latest shared data. An already signed-in register can record sales when the connection drops. Cloud refunds require internet access so both devices can see whether the sale was already refunded.

## Receipt printer

Pair a compatible 58 mm Bluetooth Classic ESC/POS receipt printer in Android Bluetooth settings. In the app, open **Settings**, choose the paired printer, and print a purchase slip after saving a sale. Open **Records** to print a copy from the saved sale. Each slip is for reference.

## Pilot checks

- Add a sample product on one device and confirm the other receives it.
- Turn off internet on one device, record a cash sale, and verify it can still print. Reconnect and confirm the sale and stock change appear once on both devices.
- Sell the same last unit from both devices while offline. The shared ledger retains both sales and shows the negative stock for the owner to review.
- Sign in as a cashier and confirm that purchase costs and owner actions are unavailable.
