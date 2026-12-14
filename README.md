# Stage Remote

Your phone becomes the clicker. Each tap plays the next animation of a presentation running on your laptop, and the phone shows the line you should be saying right now.

```
 phone (Stage Remote app)  ──Wi-Fi──▶  laptop (server.py)  ──▶  browser, full screen
   tap = next animation                 keeps the current step     5 pages, 21 animations
   shows your script line               broadcasts "I'm here"      one page flows into the next
```

## Set up (once)

1. **Phone:** install [`apk/StageRemote.apk`](apk/StageRemote.apk), or the newest build from **Releases → latest**. Android will ask you to allow installs from your browser or file manager the first time.
2. **Laptop:** you need Python 3 (no packages to install).

## Present

1. Put the phone and laptop on the **same Wi-Fi**. College Wi-Fi often blocks devices from talking to each other. If it does, turn on your phone's hotspot and connect the laptop to it.
2. On the laptop, run `laptop/start.bat` (Windows) or `laptop/start.sh` (Mac/Linux), or just `python3 laptop/server.py`. The presentation opens in your browser. Press **F** for full screen.
3. Open **Stage Remote** on the phone. It finds the laptop by itself. If it can't, tap ⚙ and type the `Phone:` address the laptop shows, like `192.168.1.5:8787`.
4. Tap anywhere on the phone for the next animation.

| On the phone | Does |
|---|---|
| Tap anywhere / **NEXT** / Volume ↓ | Next animation |
| **BACK** / Volume ↑ | Undo the last animation |
| ⚙ → Restart slides | Back to the start |

Laptop keys still work as a backup: → or Space for next, ← for back, Home to restart, **F** for full screen, **H** to hide the connection card. A mouse click also advances.

## The presentation

`laptop/presentation/` holds "Negotiation, designed": 5 pages, 21 steps, with a different hand-off between each page (curved sheet, blue wipe, iris, flood). Fonts are bundled, so it works offline.

To change the talk, edit:

- `index.html`: anything with `data-step="page.step"` appears on that click (`data-step="2.3"` = page 2, third tap).
- `steps.json`: the same steps in order, with the label and the script line the phone shows. Keep the ids in both files matching: `python3 -m unittest discover tests` checks it.

Run a different deck folder with `python3 server.py --deck path/to/folder`.

## Build the app yourself

The GitHub Action builds the APK on every push to `android/` and puts it under **Releases → latest**. To build locally with the Android SDK installed: `cd android && ./gradlew assembleRelease`.

APKs from the Action and the one in `apk/` are signed with different debug keys. If Android refuses to update the app, uninstall the old one first.

## How it talks

The laptop serves plain HTTP on port 8787 (`/api/next`, `/api/prev`, `/api/reset`, `/api/state`, and `/events` for the browser) and broadcasts `STAGE-REMOTE {"port":8787}` on UDP port 8788 every second so the app can find it. Nothing leaves your local network.
