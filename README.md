# Bangle Biometrics (Android Companion)

A lightweight Jetpack Compose companion app for **Bangle.js 2** that connects over BLE (Nordic UART Service), downloads `0db` binary files (`bio` heart rate & accelerometer logs) with CRC32 verification, stores them on disk, and displays aligned daily HR, movement, and REM-candidate charts.

## Requirements

- Watch running **`0db`** (`0db.boot.js`, `0db.info`), **`bio`** (`bio.boot.js`, `bio.wid.js`, `bio.info`), and **`ble`** (`ble.boot.js`, `ble.wid.js`, `ble.info`).
- Android Studio (for its bundled JDK `jbr` and Android SDK / `adb`), with `local.properties` pointing `sdk.dir` to your Android SDK (e.g. `/home/james/Android/Sdk`).

## CLI Build & Install

### 1. Set Environment Variables

```bash
export JAVA_HOME="$HOME/Documents/android-studio/jbr"
export PATH="$JAVA_HOME/bin:$HOME/Android/Sdk/platform-tools:$PATH"
```

*(Optional: add these two lines to `~/.bashrc` and run `source ~/.bashrc` so `java` and `adb` are available in every terminal.)*

### 2. Connect Your Phone

- **USB:** Enable **Developer options → USB debugging** on your phone, plug in a data cable, switch USB mode to **File Transfer (MTP)** if needed, and tap **Allow** on the debugging prompt.
- **Wireless (Android 11+):** Enable **Developer options → Wireless debugging**, tap **Pair device with pairing code**, then run:
  ```bash
  adb pair <IP>:<PAIRING_PORT>
  adb connect <IP>:<MAIN_PORT>
  ```

Verify the phone is detected:
```bash
adb devices
```

### 3. Build & Install

```bash
cd /home/james/Documents/banglejs2_apps/banglejs2-android
./gradlew installDebug
```

Optional — launch the app from the CLI:
```bash
adb shell am start -n com.banglejs2.biometrics/.MainActivity
```

## Usage Notes

- Bangle.js 2 only supports **one active BLE connection at a time**. Disconnect the Espruino Web IDE (or Gadgetbridge) before running BLE commands (**Load Files**, **List Syncable**, **Download Files**, **Delete Files**, etc.).
- Downloaded `0db` `.bin` files are verified with IEEE 802.3 CRC-32 and byte-length checks during BLE transfer and stored in the app's internal `filesDir/0db/` directory.
