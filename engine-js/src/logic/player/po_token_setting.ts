// PO Token is opt-out at the player request boundary. BotGuard minter setup remains available
// to the session, but no content token is attached or re-minted while the setting is off.
import { Settings } from "../../protocol/settings";
import { onEvent } from "../../transport";
import { setPoTokenEnabled } from "./pot";

const PO_TOKEN_KEY = "playback.poToken";
let poTokenEnabled = true;

export async function pullPoTokenEnabled(): Promise<boolean> {
  try {
    poTokenEnabled = (await Settings.get<boolean>(PO_TOKEN_KEY, true)) !== false;
  } catch (e) {
    console.warn("PO Token setting unavailable, keeping on: " + (e instanceof Error ? e.message : String(e)));
    poTokenEnabled = true;
  }
  setPoTokenEnabled(poTokenEnabled);
  return poTokenEnabled;
}

/** Re-read after the host reports a playback setting change. */
export function onPoTokenSettingChange(): void {
  onEvent("settings_changed", function () {
    pullPoTokenEnabled().then(function (enabled) {
      console.info("PO Token " + (enabled ? "on" : "off"));
    });
  });
}
