# Privacy policy

For the Android app **Signal K Server** (`fi.pocketsk`), made by [KEGustafsson](https://github.com/KEGustafsson). Last changed 24 December 2026.

**In short:** the app runs a Signal K server on your own phone. It sends nothing to the developer. There is no account, no advertising and no tracking. What the server knows leaves the phone only for the screens, servers and plugins you connect to it.

## What the app reads

| What | What for |
|---|---|
| Your precise location, speed and course, from the phone's GPS, while the server runs | The boat's position for charts, instruments and alarms |
| Motion sensors, compass, air pressure, temperature, humidity and light | Heel, pitch, heading, the barometer and the cabin's climate |
| The battery, and the mobile network's name and signal strength | The phone's own state, shown among the boat's data |
| Bluetooth devices you choose, and the Bluetooth sensors nearby | Reading instruments and sensors |
| USB serial adapters you plug in | Reading instruments |
| The names and addresses of Signal K servers on the boat's network | Finding the boat's main server |

You choose what the app may read, in Android's questions and in the app's sensor settings. The server works without the rest.

The server also keeps what you and your instruments put into it: routes, waypoints, charts, settings, and its users with their passwords in scrambled form.

## Where it is kept

On your phone: in the app's own storage, and in the app's folder on the phone or on the memory card you choose. A computer you connect by USB can read that folder, the server's settings and users included. Android's cloud backup is switched off for this app.

## Who can get it

- **Devices on the same network.** Tablets and plotters on the boat's Wi-Fi can read the boat's data, your position included, until you switch on security in the server. The connection is not encrypted unless you set that up in the server. **Who can reach it → This phone only** closes it to all of them.
- **The boat's main server,** if you follow one and allow the phone to send to it.
- **Plugins and webapps you install.** Others make them. They run in your server and may send its data on, as their own descriptions say.
- **npm and GitHub,** where the app downloads the server, its plugins and their release notes. They see your internet address, as with any download, and nothing of the boat's data. The version of the app from GitHub also looks there for its own updates and for the parts some plugins need.
- **People you send it to.** The app keeps a log of its own on the phone. The log, or a backup, leaves the phone only when you send it to someone.

The developer gets none of it, and nothing is sold.

## Deleting it

Everything stays until you delete it. **Server → Reset** in the app deletes the settings or everything. Uninstalling the app deletes all it keeps on the phone and its cards. Backups you saved elsewhere, and what other servers have received, stay there.

## Questions

Ask on [GitHub](https://github.com/KEGustafsson/signalk-server-android/issues), or write to the e-mail address on the app's page in Google Play. The app is not made for children. Every change to this page is in [its history](https://github.com/KEGustafsson/signalk-server-android/commits/main/docs/PRIVACY.md).
