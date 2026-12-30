# LBZ Balance

Android app that reads injector balance rates live from a 2006 LBZ Duramax (E35A ECM) through a vLinker MC+ Bluetooth LE adapter, and logs them.

## Install

On the head unit, open this link in Chrome and install the file (allow installs from Chrome when Android asks):

https://github.com/silljer28/lbz-balance-app/releases/latest/download/lbz-balance.apk

## Use

1. Truck idling in park. Close Car Scanner or any other app using the vLinker.
2. Open LBZ Balance and tap Connect. The first time, allow Nearby devices (Location on Android 11 and older, which also needs Location switched on) and pick vLinker MC-IOS; after that one tap finds it by name and connects.
3. Stop puts the adapter back to its defaults, so other apps work normally. The status line says if the adapter did not confirm it.

If something goes wrong, tap Export trace. It saves a timed record of everything sent and received to the Download folder.

Needs Android 7.1 or newer and Bluetooth LE.

Balance rates are only measured at idle. Within 2 mm³ is normal, beyond 4 is outside GM's spec. Positive means the ECM is adding fuel to that cylinder.

## How it reads them

The E35A has no Mode 22, so the app uses GMLAN dynamic packets with the adapter's formatting off (ATCAF0) and a filter that passes 7E8 and 5E8:

| Step | Command | Reply |
|---|---|---|
| Extended session | `021003` | `7E8 02 50 03` |
| Define packets | `062CFE162F1630`, `062CFD16311632`, `062CFC16331634`, `062CFB16351636` | `7E8 02 6C FE` and so on |
| Read once | `06AA01FEFDFCFB` | four frames on `5E8`, e.g. `5E8 FD 80 82 7F D1` |

PIDs 162F to 1636 are cylinders 1 to 8. Each value is `((A*256+B) - 32768) / 64` mm³. If a read comes back empty (the session lapsed), the app defines the packets again and retries once. If that fails too, it sets the adapter up from scratch first, in case the adapter itself reset.

## Code

- `app/src/main/kotlin/ca/silljer/lbzbalance/core/`: protocol, adapter link, log and trace, plain Kotlin with no Android code.
- `coretest/`: tests for the core against a simulated adapter. Run with `gradle -p coretest test`.
- `BleTransport.kt`: Bluetooth LE link. `EngineView.kt`: the cylinder tiles. `MainActivity.kt`: the screen.
- GitHub Actions tests and builds every branch, and starts the app on Android 7.1. Only `main` posts a release, which is what the head unit downloads.
