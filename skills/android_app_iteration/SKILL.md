# Android App Iteration

## Sync before touching code

- Fetch the remote and compare its head commit and app version with the local copy before every build or edit session, since another tool or session may have pushed since the last turn. Building from a stale copy wastes a device test round and can revive features the user already deleted.

- Read the repository guide files, then verify them against the source and recent commits before trusting them, since project notes lag the code. Report any conflict and follow the source until the guide is updated.

- Confirm the exact target in one short line when a short instruction could mean the app being built, a different app, a content source, or a screen inside one of them. A wrong target costs more rounds than one question.

- Preserve deletions while syncing. Check that removed sources, buttons and debug controls stay removed in the merged result, and that kept controls such as loading and pause indicators were not dropped by an optimization pass.

## Respect the build and upload gates

- Treat changing code, building a package and uploading code as three separate permissions. Finish the code change, then ask whether to build, and upload only when the user says to upload.

- Batch related changes into one build and one upload where the user allows it, since each device action and repository write can raise its own approval prompt.

- Keep packages, signing keys, cookies, tokens and raw logs out of the repository. When the user asks for code and project skill files together, include both in the same upload and say what was left out.

- Prove one call to the paired computer works before a batch of device actions, and stop and recheck the front window and any approval prompt when a device call fails instead of repeating the same call in a loop.

## Check the interface before the device does

- Render or mock the changed screen at phone aspect ratio and inspect it yourself before building, covering icon position, size, spacing, center alignment of icon and label, and alignment with neighboring controls. Do not use the user's phone as the first layout check.

- Walk every state the change touches, including on and off, hidden and shown, after swiping to the next item, after switching source or tab, and in any mode where the control should disappear. A hide rule that only applies to the current item will leak back on the next swipe.

- Persist toggle states the user expects to survive a restart, and verify the stored value is read back on launch rather than reset by a default.

- Offer layout options grounded in popular apps the user named or in simple proven patterns, with icons kept and clutter removed. When the user rejects a layout as messy, change the structure instead of nudging the same arrangement.

## Debug from logs, not guesses

- Read the newest online log first when the app already uploads logs, instead of asking the user to copy files again. Say which log version and time you read so a stale log is not mistaken for the current build.

- Verify log retention by counting what remains after upload, and fix the deletion logic when local copies pile past the agreed cap. Deleting only after a confirmed upload keeps evidence when the network fails.

- Add targeted log lines or temporary debug buttons when a failure is silent, make sure a row of buttons wraps instead of overflowing, and remove the debug controls and dead code paths once the question is answered.

- Separate what works in a desktop browser from what the phone app can request. A guest page loading on desktop does not prove the same feed is reachable from the app, so name the evidence for each route tried and stop repeating a route the logs already ruled out.

- When a claimed button or feature does not appear on the device, check the built version, the visibility condition and the layout bounds before rebuilding. Report which of those was wrong instead of sending another package on hope.

## Build, sign and deliver

- Compare the signing fingerprint of the installed app with the new package before installing. When they differ, stop and explain the data loss from uninstalling, and back up app data first if the user chooses to switch signatures. Never uninstall automatically to force an install.

- Keep one fixed signing key outside the repository and build every package with it, so later versions install over earlier ones and keep user data.

- Verify the finished package by version name, version code, size and hash, and state plainly what was not tested on a real device.

- When direct installation to the phone is not available from your environment, say so once and give the exact file location and the one command the user runs. Do not keep promising a direct install that the device route cannot do.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.

- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.

## Alternatives for better results

- Keep a short version ledger with the change, the log evidence and the device verdict for each build, so a regression can be traced to the build that introduced it.

- Test playback fixes against the slowest source and the highest quality tier the user asked for, since an average case can hide stutter, mosaic frames and uneven volume that only appear at the extremes.
