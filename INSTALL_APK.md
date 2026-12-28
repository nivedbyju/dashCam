# Get the installer (APK) without Android Studio

1. Create a free account at github.com and make a new repository (name: dashcam, Private is fine).
2. Upload everything from this folder to the repository (Add file > Upload files). Drag the
   files and folders (app, build.gradle.kts, settings.gradle.kts, gradle.properties, .github).
   If your browser skips the hidden `.github` folder: Add file > Create new file, type the name
   `.github/workflows/build.yml`, and paste the contents of `github-workflow-build.yml`.
3. Open the Actions tab. The "Build APK" run starts by itself (about 5 minutes).
   If it doesn't: Actions > Build APK > Run workflow.
4. When it shows a green tick, open the run and download `DashCam-APK` under Artifacts.
   Unzip it to get `app-debug.apk`.
5. Send app-debug.apk to your phone (USB, email, Google Drive), tap it, and allow
   "Install unknown apps" when asked.
6. Open the app and allow Camera, Microphone, Location and Notifications.

If the run shows a red cross, open it, copy the error text, and send it to Claude to fix.
