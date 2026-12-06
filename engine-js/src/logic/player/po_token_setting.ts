// The app's PO Token setting. Off: the minter still runs (base.js needs the BotGuard environment),
// but every mint answers an empty token, so requests go out without one.

import { Settings } from "../../protocol/settings";

const PO_TOKEN_KEY = "playback.poToken";

let poTokenEnabled = true;

/** Re-reads the host setting. A host without a settings store answers on (today's behaviour). */
export async function pullPoTokenEnabled(): Promise<boolean> {
  try {
    poTokenEnabled = (await Settings.get<boolean>(PO_TOKEN_KEY, true)) !== false;
  } catch (e) {
    console.warn(
      "po token setting unavailable, keeping on: " + (e instanceof Error ? e.message : String(e)),
    );
    poTokenEnabled = true;
  }
  return poTokenEnabled;
}

/** [mint], or an empty token while the setting is off. */
export function gatePoToken(mint: (id: Uint8Array) => unknown): (id: Uint8Array) => unknown {
  return function gatedPoToken(id: Uint8Array) {
    return poTokenEnabled ? mint(id) : new Uint8Array(0);
  };
}
