# Python Studio — native Android companion for Termux

This is a **native Android app project**, not a website, PWA, or Termux fork. It uses Termux's documented `RunCommandService` to start and stop Python projects in the existing Termux installation. It does not patch or replace any Termux source file.

## What it does

- Native Android UI named **Python Studio**.
- Select a project directory using Android's Storage Access Framework.
- Verify `app.py` and detect `requirements.txt`.
- Save multiple project configurations locally.
- One-tap START and STOP through `com.termux.app.RunCommandService`.
- Create an isolated virtual environment per project under Termux's private cache.
- Install `requirements.txt` only when its content changes.
- Poll the configured local port and open Chrome when it becomes reachable.
- Capture startup output in `.python-studio.log` inside the chosen project folder.

The project port must match the port that the selected `app.py` actually listens on. Python Studio passes `PORT` and `APP_PORT` environment variables, but it does not rewrite the user's Python source file.

## One-time Termux setup

Install/open the official Termux app first. In its terminal, run:

```sh
pkg install python -y
mkdir -p ~/.termux
touch ~/.termux/termux.properties
sed -i '/^[[:space:]]*allow-external-apps[[:space:]]*=/d' ~/.termux/termux.properties
printf '\nallow-external-apps=true\n' >> ~/.termux/termux.properties
termux-reload-settings
termux-setup-storage
```

Grant Termux shared-storage access when Android asks. Then install Python Studio and grant **Run commands in Termux environment** to Python Studio in Android Settings → Apps → Python Studio → Permissions → Additional permissions.

`allow-external-apps=true` is a powerful setting: it lets an app with the Termux `RUN_COMMAND` permission execute commands in Termux's user context. Install Python Studio only from a trusted build and do not grant this permission to untrusted apps.

## Build an installable APK with GitHub Actions

The supplied workflow is placed at the root of the full Termux source repository and builds only this companion module. No existing Termux file is edited.

1. Add the `python-studio-native/` directory and `.github/workflows/build-python-studio.yml` to the root of your GitHub repository containing the Termux source.
2. Push the commit to GitHub.
3. Open **Actions → Build Python Studio APK**.
4. Download the `python-studio-debug-apk` artifact from the completed workflow run. The APK is signed with the standard Android debug key and can be installed directly on your Android device after enabling installation from that source.

The Android SDK is provisioned by the workflow. A local APK is not included in this source bundle; it must be produced by the Android build job.

## Local build

Requires JDK 17, Android SDK platform 35 and build tools 35.0.0, and Gradle 8.10.2:

```sh
gradle --no-daemon assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`.

## Package

Application ID: `com.prakash.pythonstudio`  
Minimum Android: 8.0 (API 26)  
Target SDK: 35
