# 英语无字幕情景剧 (English Scene Video)

## Anchor the script in the picture

- Write the scene and the dialogue together so every key word in the closing line is visible on screen when it is spoken, since a learner guessing from the picture cannot use a metaphor with no matching object or action.

- Check the logic chain line by line before generating, so each line follows from what the previous speaker said and from what the viewer can see, and rewrite any line that only works because a famous quote needs a home. A cinematic scene with near-meaning everyday dialogue is fine when exact film lines are not required, and paraphrase rather than resubmitting a recognizable line a provider has already blocked.

- Give every speaker a continuous visible action while talking, such as walking, carrying, fixing or reacting, and state that action in the prompt, since characters standing still to deliver lines read as stiff even when the dialogue is right. Vary casting across a batch when the user wants variety, for example older people, children or a nurse, instead of repeating the same young adult pair.

- Prefer a harder complete sentence over a short simple exchange when the user asks for more difficult dialogue, and raise difficulty through vocabulary and sentence structure rather than through speed.

- Keep the requested format exact, such as English dialogue with no subtitles and no readable text overlay, and put that ban in the generation prompt rather than assuming the model will infer it.

## Fit the dialogue to the verified duration

- Budget the dialogue from the duration the model actually delivers, not the duration requested, since a free tier can return a much shorter clip than the parameter asked for.

- Allow roughly two spoken words per second and cut lines until the script fits at a normal speaking pace instead of asking the model not to rush an overlong script. Also fill the clip, since three short lines in a 15 second scene leave dead air, so add exchanges or lengthen lines until dialogue covers most of the duration, keep gaps only where a visible action or reaction needs them, and ask in the prompt for continuous conversation with no long silent pauses.

- Reject a model for this task when its real clip length cannot hold the dialogue at normal pace, even when its picture quality is good, and say which specification it failed.

- Split a longer scene into segments only when character and setting continuity can be held across the join, and warn that stitched segments can change faces and voices.

## Vet a free model before signing up or generating

- Classify the offer by modality before anything else, since free tokens usually buy text, an image model only makes stills, and a text model writing animation code does not produce live actors speaking dialogue. Name that plainly in the first report so a text or image route is never presented as a video route, and only count it as useful for scripts or reference images.

- Verify the free offer against the exact job before asking the user to register, covering maximum clip length, native intelligible dialogue rather than ambient sound, aspect ratio, forced watermark or AI label, and whether the free route is an API or only a web page. Check the terms for the user's own region and account, since another region can be quoted several times the daily credits.

- Report a free offer in stages and never state a promotional claim as fact before checking it, separating what the promotion says, what the provider's official pages say, what the signed-in console balance actually shows, and whether a real generation call succeeds from the environment that will use it. A model list response does not prove generation works, since per network or shared egress account caps can block the generation endpoint while the balance still shows the full grant, so name the stage reached and what remains unverified.

- Distinguish credits already in the account balance from credits earnable through tasks, check-ins or consecutive-day streaks, and compare the remaining balance, not the headline grant, with the cost of one generation at the chosen settings before promising a free clip. Watch for per-generation caps that skip free credits above a threshold, advertised grants that never reach the balance, and points that open a paywall instead of generating. Treat a streak as fragile when check-in needs a verification challenge that automation may not pass, confirm the day count actually incremented in the console, and give the user one same-day manual step before the deadline instead of assuming the scheduled check-in landed.

- Check what ends the free route, including trial expiry, a billing start date, real name verification, a required top up and automatic charging after free quota runs out, and turn on any stop at free quota control before generating.

- Recheck a connected provider in its connector doc and its current pricing page before stating what it can do, since a provider can have a free video model beside free text models and free terms change without notice.

- Check community low-memory builds before declaring a local model impossible on the user's hardware, since official video memory requirements do not rule out quantized, distilled or offloading variants that lower the floor, and a timing measured on a silent model does not prove a dialogue model duration or speed. Weigh video memory against resolution and clip length together, confirm system memory and disk space, and propose a short low-resolution test with clear stop criteria for runtime and dialogue clarity instead of promising the full target clip or ruling the route out.

- Keep a short tried and rejected list with the project notes, naming the failing specification for each model, so a later session does not register again for a route already ruled out.

- Stop every parallel attempt for a provider or scene as soon as the user says to drop it, and do not keep a cancelled route running in the background.

- When the user authorizes a fallback chain, move to the next free route on your own when one fails, within the limits they set such as no payment, no card and no membership, and report results in batches instead of asking after each failure. Do not declare free routes exhausted, since new aggregators, trial credits and check-in offers keep appearing, so state what has been checked, what specification each route failed, and keep widening the search categories.

## Check the clip before calling it done

- Measure the finished file for duration, dimensions and an audio track, and sample frames to confirm the anchor object or action is clearly visible and no subtitles, readable text or unexpected watermark appeared.

- Verify the spoken words themselves by listening or transcribing when a route is available, since an audible track can still carry unintelligible speech or a duplicated trailing line, and label the dialogue unverified when neither check is possible instead of presenting the clip as a success. Send the exact dialogue text with the delivery note, outside the video, so the user can check a line they could not hear and see what an idiom means without subtitles in the clip.

- Compare the delivered clip with the agreed specifications and report each miss plainly, such as too short, speech too fast or unclear, weak visual anchor or forced label, before offering the next route.

- Deliver the file to the folder the user named without waiting to be reminded, verify it arrived with the expected size, and name each model version distinctly so a new attempt never overwrites an earlier one. When that folder is on a device that is offline, say the placement is still owed, keep it queued, and complete it when the device returns instead of reporting the clip as delivered.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.

- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.

## Alternatives for better results

- Generate the picture with a model that cannot speak clearly and add separately synthesized dialogue only when the user accepts imperfect lip sync in exchange for intelligible speech.

- Prepare the script, reference images and prompt while a quota or free window is unavailable, so generation can start immediately when access returns instead of redoing the setup.
