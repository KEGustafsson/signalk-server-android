# Privacy policy

For the Android app **Signal K Server - Community** (`fi.pocketsk`), made by [KEGustafsson](https://github.com/KEGustafsson). Last changed 30 December 2026.

**In short:** the app runs a Signal K server on your own phone. It sends nothing to the developer. There is no account, no advertising and no tracking. What the server knows leaves the phone only for the screens, servers and plugins you connect to it.

## What the app reads

| What | What for |
|---|---|
| Your precise location, speed and course, from the phone's GPS, for as long as the server runs, also when the app is closed or not in use | The boat's position for charts, instruments and alarms |
| Motion sensors, compass, air pressure, temperature, humidity and light | Heel, pitch, heading, the barometer and the cabin's climate |
| The battery, and the mobile network's name and signal strength | The phone's own state, shown among the boat's data |
| The names and addresses of the Bluetooth devices paired with the phone, and what Bluetooth devices nearby send out | Letting you choose your instruments, and reading them and Bluetooth sensors |
| USB serial adapters you plug in | Reading instruments |
| The names and addresses of Signal K servers on the boat's network | Finding the boat's main server |
| The phone's name | Telling the boat's main server which phone asks to follow it |

You choose what the app may read, in Android's questions and in the app's sensor settings. The server works without the rest.

The server also keeps what you and your instruments put into it: routes, waypoints, charts, settings, and its users with their passwords in scrambled form. If you follow the boat's main server, the app keeps the key that server gave it.

## Where it is kept

On your phone: in the app's own storage, and in the app's folder on the phone or on the memory card you choose. A computer you connect by USB can read that folder, the server's settings and users included. Android's cloud backup is switched off for this app.

## Who can get it

- **Devices on the same network.** Tablets and plotters on the boat's Wi-Fi can read the boat's data, your position included, until you create the server's admin user, which switches its security on. Even then, what your instruments on USB and Bluetooth send, a GPS's position included, stays readable on the network at the server's NMEA 0183 port (10110), which asks for no password. The connection is not encrypted unless you set that up in the server. **Who can reach it → This phone only** closes all of it to them.
- **The boat's main server,** if you follow one. When it is asked for access it gets the phone's name and a random number that stands for this phone. It gets the phone's sensors and serial devices only if you switch that on.
- **Plugins and webapps,** those that come with the server and those you install. Others make them. They run in your server or your browser and may send its data on, as their own descriptions say. Freeboard-SK, the chart that comes with the server, for example gets its maps from OpenStreetMap and OpenSeaMap, which then see your internet address and the area you look at.
- **npm and GitHub,** where the app downloads the server, its plugins and their release notes. When you open the server's own list of plugins, it also gets their pictures, descriptions and ratings from npm, GitHub, unpkg.com, jsdelivr.net and signalk.org. All of them see your internet address, as with any download, and nothing of the boat's data. The version of the app from GitHub also looks there for its own updates and for the parts some plugins need.
- **People you send it to.** The app keeps a log of its own on the phone. The log, or a backup, leaves the phone only when you send it to someone.

The developer gets none of it, and nothing is sold.

## Deleting it

Everything stays until you delete it. **Server → Reset** in the app deletes the settings or everything. Uninstalling the app deletes all it keeps on the phone and on a memory card that is in it. A card that is not in the phone at the time keeps the app's folder, the copy of the server's settings and users included: delete the folder `Android/data/fi.pocketsk` on it yourself. Backups you saved elsewhere, and what other servers have received, stay there.

## Questions

Ask on [GitHub](https://github.com/KEGustafsson/signalk-server-android/issues), or write to the e-mail address on the app's page in Google Play. The app is not made for children. Every change to this page is in [its history](https://github.com/KEGustafsson/signalk-server-android/commits/main/docs/PRIVACY.md).
