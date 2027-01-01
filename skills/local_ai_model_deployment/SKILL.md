# Local AI Model Deployment

## Verify the machine before judging fit

- Read the current CPU, graphics memory, system memory size and type, and free disk space on each relevant drive from the paired device, a hardware scan or a user screenshot before sizing a model. Do not repeat remembered specifications as fact when they decide whether a model fits, and label any specification you could not verify.

- Compare the quantized model size plus context and runtime overhead with graphics and system memory together, and check quantized, distilled and offloading variants before calling a model impossible or promising the full-size version. Separate vendor speed claims on other hardware from the speed you expect on this machine, and label that expectation as an estimate.

- State what the local route cannot do beside what it can, covering fixed model lists, missing local APIs, tool and editor integration, context limits and quality loss from heavy quantization, so the user chooses with the tradeoffs visible.

## Verify the download route before installing

- Test that the model host is reachable from the network that will download it before installing the runner or promising a large model, by fetching a manifest or small file or starting the download and confirming bytes actually move. An installer downloading quickly from one host does not prove the model host works, and a desktop app does not use a browser-only proxy.

- Identify the exact model files, revision, sizes and destination folder before a multi-gigabyte download, including any manifest or checksum file the runner needs to recognize a manually placed model. When the direct host is unreachable, give a verified mirror or manual placement route with exact filenames, or say plainly that the route is blocked.

- Confirm the install directory the user named separately from the default model and data directory, which often sits on the system drive, and report both before downloading. Change the model location first when the user wants models in the named directory, and do not report the named directory as the whole footprint.

## Install in the exact place and prove it runs

- Prove one call to the paired computer works and bring the target window to the front before a batch of device actions, and stop and recheck the front window and any approval prompt when a device call fails instead of repeating the same call in a loop.

- Offer a small model or short smoke test before a large download when compatibility or speed is uncertain, with stop criteria for load success, answer quality and measured speed, and respect the user's choice to go straight to the large model or stop.

- Verify the finished install by its version, executable location and hardware scan result, then load the model and run one real prompt before calling it usable. Report measured speed from this machine, and name what remains untested such as web search, tool use or editor integration.

## Remove it cleanly when the user rejects it

- When the user says to uninstall, remove the program together with its models, settings and chat data, installers and shortcuts as the user directs, rather than leaving the largest files behind. Verify the named install folder and the app data folder afterward and report what is actually gone and what, if anything, remains.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.

- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.

## Alternatives for better results

- Compare a smaller quantized model that fits comfortably with a larger heavily quantized one, since the smaller model can answer faster and more reliably even with fewer parameters.

- Keep a cloud or free hosted route as the comparison point for quality and speed, so the local route has to earn its disk space and download time.
