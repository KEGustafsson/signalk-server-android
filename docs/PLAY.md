# The Play Store version

Google Play has rules the GitHub version cannot follow, so the Play Store gets a version of its own, built from the same code. This page says what is different, how to make it, and what to answer in Play Console.

## What is different

| | GitHub version | Play Store version |
|---|---|---|
| Updates of the app | The app finds and installs them | Google Play does. The app has neither the code nor the permission |
| Updates of Signal K Server, plugins and webapps | In the app, from npm | The same |
| Native parts some plugins need (SQLite, serial ports) | Fetched from this repository's `prebuilds` Release | Packed in the app. No others are fetched, and native code that came another way is not loaded |
| npm packages' install scripts | Run when the server itself is installed | Never run |
| Privacy policy | [PRIVACY.md](PRIVACY.md) | The same, with a link on the Phone tab |

So a plugin whose native part is not in the app does not work there. Once an app update brings the part, install the plugin again. **Server → Missing Android builds** names the parts that were missing when plugins were installed. A plugin that brought its own part and was installed with the GitHub version is not named there. If it stops working after a change to this version, **Server → Log** names the file that "did not come with the app": install the plugin again.

In the code: the build type `play` in `app/build.gradle.kts`, `app/src/play` (`own-addons.js` there keeps native code to the app's own), `BuildConfig.PLAY`, and `POCKETSK_OWN_BUILDS` for the server and npm on the phone (`NodeRuntime`, `runtime-tools/npm/prebuilds.js`).

## Making it

1. On GitHub: **Actions → Play Store → Run workflow**, on `main`.
2. When it is done, download **SignalKServer-…-play** from the run's page. It holds two files:
   - the `.aab`, for Play Console;
   - an `.apk` of the same version, to try on a phone first (a 64-bit ARM one, as nearly all are). It installs over the GitHub version and keeps the data, if it is as new or newer.

Google Play takes each version number once. The number is the commit count, so a second upload needs a new commit on `main`.

On your own computer: `gh release download prebuilds --clobber -D app/build/prebuilds`, then `./gradlew bundlePlay` (or `assemblePlay` for the APK).

## The first time in Play Console

1. **Open a developer account** at [play.google.com/console](https://play.google.com/console).
2. **Create the app:** name, language, App, Free.
3. **Upload the `.aab`** as an internal test, for yourself. Google may not review an internal test.
4. **Choose the signing key, before the first open test or public release.** Google makes a new key unless you say otherwise. In **Play app signing** choose **Change key**, then **Provide a copy of your app signing key**, and follow the steps there with the release keystore. With the same key in both places, people can change between the GitHub and the Play version without losing anything. With another key they would have to uninstall first.
5. **Fill in App content** and the store page, below. An internal test needs none of it, a closed test all of it.
6. **Start a closed test.** A personal account opened after 13 November 2023 needs at least 12 testers for 14 days in a row before it may publish.
7. **Apply for production access,** then release.

For each update after that: make a new `.aab`, upload it, and write what is new.

## Answers for App content

You answer for these, so read them before you send them.

- **Privacy policy:** `https://github.com/KEGustafsson/signalk-server-android/blob/main/docs/PRIVACY.md`
- **Ads:** none.
- **App access:** everything is open, no login. For the reviewer:
  > Tap Install in the setup and wait a few minutes: the app downloads Signal K Server from npm (about 90 MB, JavaScript). Native files that come with some packages are never run: the app has its own. Then tap Start the server. Open the admin UI shows the server in the browser. A second phone or tablet on the same Wi-Fi opens the address on the Home tab.
- **Content rating:** a utility. No to all the questions on violence, sex, gambling and the like. Yes if it asks whether the app shows a user's location to others: the devices on the boat see it.
- **Target audience:** 18 and over.
- **Government apps:** no.
- **Financial features:** none. Every developer has to say so.
- **Health apps:** no health features. Every developer has to say so.
- **Data safety:** by Google's words, data that leaves the phone for another device counts as collected, even when it stays on the boat. So the careful answer is:
  - Precise location: collected, not shared, optional, for app functionality.
  - Device or other IDs: collected, not shared, optional, for app functionality. The boat's data names Bluetooth instruments by their address, and the boat's main server gets a random number for the phone.
  - Encrypted in transit: no. The server speaks plain HTTP on the boat's network unless the owner sets up SSL.
  - Accounts: people cannot create one with the app. The admin user is the server's own, made and kept on the phone, and Google does not count accounts "created and operated offline".
  - Deletion: the user deletes everything in the app, under Server → Reset.
- **Precise location** (asked of apps for Android 17, needed from 27 January 2027). Use: live tracking.
  > The phone's GPS is the boat's position on every chart and instrument connected to the server, once a second for the whole trip, and what an anchor alarm watches. An approximate location can be kilometres off, and the location button gives one position at a time.
- **Foreground service, connected device.** Use: continuous data transfer to an external device.
  > The phone is the hub of the boat's data. Instruments, chart plotters and tablets stay connected to it over Wi-Fi, USB and Bluetooth for the whole trip, with the phone's screen off. The user starts the server with a button, or lets it start with the phone by a switch in the app, and stops it in the app or in its notification. If Android delayed or stopped it, every screen on board would lose position, depth and wind at once, and an anchor or depth alarm would not sound.
- **Foreground service, location.** Use: user-initiated location sharing. (Navigation is for an app that guides a trip itself.)
  > The user starts the server with a button. While it runs, it sends the phone's position to the boat's charts and instruments, also with the phone's screen off, until the user stops it. If it stopped by itself, the boat would stand still on the chart.
- **The videos for both.** Pair the Bluetooth instrument with the phone beforehand: Google wants to see the app, not Android's settings. Then film one phone: allow the location under Devices → This phone's sensors, start the server on Home, switch the instrument on under Devices → Bluetooth (or plug one in and allow it under Devices → USB), open a chart on a tablet over Wi-Fi, lock the phone, and show that the chart still follows.
- **Full-screen alarm:** the app is not an alarm clock or a phone, so say so. People then allow the alarm in Android's settings, which the app opens for them, as in the GitHub version.
- **Local network** (Google will ask from June 2027, needed from 25 August 2027). Use: peer-to-peer interaction.
  > Tablets, chart plotters and instruments connect to the server on this phone over the boat's network. They connect in, and the user does not pick them on the phone, so a device picker cannot replace the permission.

Google asks two more things of the account, not of the app:

- **Trader or not:** needed from every account by 1 February 2027, and from a new one at once. Someone who gives the app away as a hobby is usually not a trader. Read Google's explanation before you answer, since it is about your own situation.
- **The package name:** `fi.pocketsk` has been in use on GitHub, so Console may ask you to prove that its key is yours. It then gives you a short text to put in a file named `adi-registration.properties` in `app/src/play/assets`, and wants an APK signed with the release key. The **Play Store** workflow makes one.

## Store page

- **Name:** Signal K Server - Community, so that nobody takes it for the Signal K project's own app. Google allows 30 characters. The project has approved its logo in the app's icon; have it agree to the name as well.
- **Category:** Maps & Navigation.
- **Short description** (80 characters at most):
  > Your phone as the boat's Signal K server: charts, instruments, sensors, alarms.
- **Full description:**
  > Turn a spare Android phone or tablet into your boat's Signal K server.
  >
  > This is a community app. The Signal K project did not make it and is not responsible for it.
  >
  > The app runs the real Signal K Server, the same one a Raspberry Pi runs, with its admin UI, plugins and webapps. It keeps the server running with the screen off, all day long.
  >
  > • See the boat's data on every screen aboard: tablets, laptops and chart plotters on the boat's Wi-Fi open the server's address in a browser.
  > • Connect instruments: GPS, AIS and NMEA 0183 over USB or Bluetooth, and with a plugin Bluetooth sensors such as Ruuvi tags.
  > • Use the phone as a sensor: position, speed and course, heel and pitch, heading, air pressure, battery.
  > • Hear the alarms: an anchor or depth alarm rings and vibrates, and fills the locked screen if you allow it.
  > • Keep charts aboard, on the phone or on a memory card.
  > • Follow the boat's main Signal K server, if it already has one.
  > • Stand watch at night with a red filter over any app.
  >
  > You need Android 10 or later, an internet connection for the first start (about 90 MB), and a charger, since a server runs all day.
  >
  > Not a replacement for official charts and proper navigation.
  >
  > The app is free and open source: github.com/KEGustafsson/signalk-server-android
  >
  > The Android robot in the icon is reproduced or modified from work created and shared by Google and used according to terms described in the Creative Commons 3.0 Attribution License. Android is a trademark of Google LLC.
- **The icon** shows the Signal K project's logo, with the project's approval, and the Android robot. Google allows the robot with the line above, keeps the trademark, and wants to see such pictures first: send yours with [its brand form](https://support.google.com/contact/partner_brand_approval).
- **Pictures:** two to eight screenshots, best taken on a phone and at least 1080 pixels wide; an icon of 512 × 512 pixels; and a banner of 1024 × 500 pixels, without transparency.

## What may still go wrong

- The server and its plugins are JavaScript from npm. Google's rules allow that for code an interpreter runs, but a reviewer may still object. The server would then have to be packed into the app. Some of the packages bring native files for several systems, two of them for Android. The app never runs those, but the rule speaks of downloading.
- Google counts more than two hours a day of keeping the phone awake as too much. A server does that by its nature, so the store page may show a battery warning.
