# Free LLM API Quota

## Pin the exact model and client settings

- Copy the model ID from the provider console exactly as shown, including letter case, dots, slashes and any date suffix. A near match such as a lowercase or dotless variant can return a model not found error even when the quota is real.

- Give the base URL, the model ID and the key step as one copyable block for the client the user actually uses, and warn before creation when the full key is shown only once.

- Keep keys out of chat, screenshots, memory and skill files. Use the secure entry flow when a key must be stored, and when a screenshot already exposed a key, say so and offer rotation instead of repeating the value.

- Read the error before changing settings. A payment or subscription error means the free route is closed or exhausted, a model error points at the ID, and a rate limit error can mean a shared global cap rather than the user's own quota.

## Verify the free offer in stages

- Report the stage reached and never state a promotion as fact before checking it, separating what the promotion says, what the provider's official pages say, what the signed-in console balance shows, and whether a real call succeeds in the user's client.

- Recheck a previously free provider before recommending it again, since a free window can end before its advertised date and a saved connector note can go stale.

- State the quota mechanics that decide real use, covering the reset time and its timezone, whether unused quota rolls over, whether cached tokens count against it, any points conversion, and the rate limit that applies after any launch promotion ends.

- Name what registration actually requires, such as real name verification, a top up to unlock a larger grant, or a card on file, and do not present a larger paid tier as the free offer. Respect the limits the user set, such as no payment and no card.

- Confirm the model the user asked for is the model the quota covers. A large token grant for an unnamed or different model is not a substitute when the user named a specific one, so say what is known and unknown about the underlying model.

## Judge usable, not just large

- Measure or ask for first token delay and output speed on a real task in the user's client, since a huge quota that answers very slowly fits batch work and not interactive coding.

- Check the capabilities the work needs beside token count, such as context length, tool calling and code quality on the user's own task, and label anything untested.

- Rank the working routes into a fallback order by quota, speed and reset time, and say which route suits interactive work and which suits slow bulk work.

- When the user authorizes a fallback chain, move to the next provider on your own when one fails, within the limits they set, and report results in batches instead of asking after each failure.

## Keep the tried list current

- Record each provider tried with the stage reached and the failing specification, such as free window ended, global rate limit, model mismatch or too slow, so a later session does not register again for a route already ruled out.

- Stop recommending a provider once its free route is verified closed, even when an old promotion page or connector description still advertises it, and say when that verdict was checked.

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.

- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.

## Alternatives for better results

- Compare a smaller daily quota on a fast route with a huge quota on a slow route against the user's real session length, since the fast route can finish more work before either quota matters.

- Prepare the client configuration for the fallback route while the current quota still works, so an exhausted quota becomes a settings switch instead of a new registration hunt.
