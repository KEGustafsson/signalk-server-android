// SPDX-License-Identifier: EUPL-1.2
"use strict";

/**
 * In the Play Store's version of the app alone (docs/PLAY.md), loaded into every node like the
 * preloads (NodeRuntime): Google Play lets an app run no native code but what came with it. Native
 * code gets into node as an addon, so each one is looked at as it is loaded, and only a file that
 * is byte for byte one of the app's own builds is let in. Those are listed in `addons.sha256`,
 * which the app's build makes and NodeRuntime unpacks beside the builds.
 *
 * Asked at the load, not cleaned up after npm: an install that was cut short, or that the GitHub
 * version made before this one took its place, may leave native code there, and none of it runs.
 *
 * It keeps the app to that rule, and is no fence against a plugin that sets out to get round it:
 * a plugin runs with all the server's rights, on a phone as on a Raspberry Pi.
 */

const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");

if (process.env.POCKETSK_OWN_BUILDS === "1") {
  const list = path.join(process.env.POCKETSK_PREBUILDS ?? "", "addons.sha256");
  const dlopen = process.dlopen;
  let own = null;
  process.dlopen = function (module, filename, ...flags) {
    own ??= new Set(fs.readFileSync(list, "utf8").split("\n"));
    if (!own.has(crypto.createHash("sha256").update(fs.readFileSync(filename)).digest("hex"))) {
      throw new Error(`${filename} did not come with the app, which runs no other native code`);
    }
    return dlopen.call(this, module, filename, ...flags);
  };
}
