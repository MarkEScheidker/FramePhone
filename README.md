# FramePhone

See your Android screen on a tracked virtual phone in SteamVR. A brief marker
aligns the phone with Steam Frame. ARCore follows its motion after the marker
disappears.

**Experimental.** Wireless mirroring still needs verification on Steam Frame.
Use an ARCore-compatible phone running Android 12 or newer, Bluetooth and a
trusted Wi-Fi network shared by both devices.

## First connection

1. Install the Android APK. On Steam Frame, allow the `.run` file to execute,
   open it in desktop mode and approve camera access. Start SteamVR.
2. Open FramePhone on Android. Enter the outside width and height of the phone
   in millimetres. Tap **Pair headset**, grant the requested permissions and
   choose Steam Frame. Confirm only if both screens show the same code.
3. To mirror, open **Developer options → Wireless debugging** on Android.
   If Developer options is missing, tap **Build number** seven times in
   **About phone**. Turn on wireless debugging and tap **Pair device with
   pairing code**.
4. On Steam Frame choose **Set up mirroring**. Check the phone address, enter
   the port after the colon and the six-digit code. Keep the code open until
   pairing completes.
5. Put on the headset. Unlock the phone and hold the whole marker in view.
   Keep the phone screen on while using it.

**Wireless debugging grants the headset broad access to the phone.** FramePhone
requests video only. Pair only a headset you control. To revoke access, remove
the headset under **Wireless debugging → Paired devices**. Forgetting the
FramePhone connection alone does not revoke Android debugging authorization.

## Everyday use

Open FramePhone on the headset. Leave Bluetooth and wireless debugging on.
If Android asks, tap **Resume tracking**. Use **Disconnect** to stop sharing.

| If you see | Try this |
| --- | --- |
| Looking for your phone | Open the Android app and tap Connect. Check Bluetooth and Wi-Fi. |
| Connecting screen | Check Wireless debugging after a reboot or Wi-Fi change. In Check mirroring, enter the port on the main Wireless debugging page with the code blank. This port differs from the pairing port. |
| Pairing failed | Generate a fresh pairing code. Use the port shown next to that code. |
| Align your phone | Allow camera and overlay access. Tap Retry tracking and hold the phone in front of the headset. |
| A black area in one app | Some apps protect sensitive content from capture. |

## Build

- **Android:** Open `phone/` in Android Studio with SDK 36 and JDK 17, or run
  `./gradlew :app:assembleDebug` there (`gradlew.bat` on Windows).
- **Steam Frame:** On ARM64 Linux with Docker or Podman, run
  `bash frame/build.sh`. The installer is `frame/build/dist/FramePhone-arm64.run`.
  Building ARM64 on x86 Linux requires QEMU and binfmt.
- **GitHub Actions:** The Build workflow produces both artifacts. Debug APKs
  signed by different builders may require uninstalling the previous app and
  pairing again.

Press **Ctrl+Shift+D** on Steam Frame for diagnostics. Escape returns to the
main window. Android diagnostics are under **Details**.

[License](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)
