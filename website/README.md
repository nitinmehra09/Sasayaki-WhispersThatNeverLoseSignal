# Sasayaki website

This Vite site is deployed on Vercel. Its Android download uses the signed debug APK as a static build input.

From the repository root, assemble the preview and build the site in PowerShell.

```powershell
.\gradlew.bat :app-android:assembleDebug
New-Item -ItemType Directory -Path 'website/public/downloads' -Force | Out-Null
Copy-Item -LiteralPath 'app-android/build/outputs/apk/debug/app-android-debug.apk' -Destination 'website/public/downloads/OmniMesh-0.2.1-preview.apk'
Set-Location website
npm ci
npm run build
```

The Vercel configuration keeps the download URL stable and serves the file as `Sasayaki-0.2.1-preview.apk`. Prepare the APK before building or uploading the site for deployment. Git ignores generated Android packages.
