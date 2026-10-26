# Portal Voice Compat

A tiny **server-side-only** Fabric mod for Minecraft 1.21.1 that makes
[Simple Voice Chat](https://modrinth.com/mod/simple-voice-chat) proximity voice
audible **through [Immersive Portals](https://modrinth.com/mod/immersive-portals) portals**.

**The problem:** SimpleVC routes proximity voice per-dimension. Walk through a
portal and you're in a different `ServerLevel`, so friends on the other side
can't hear you — even though Immersive Portals lets them *see* you.

**The fix:** this addon listens to SimpleVC's `MicrophonePacketEvent` (without
cancelling it, so normal voice is untouched), computes a
*portal-aware distance* for listeners who are out of direct range (other
dimensions, or far away in the same dimension)
(`speaker → portal → portal exit → listener`, mirroring how Immersive Portals
itself does cross-portal sounds), and sends those listeners a
`LocationalSoundPacket` placed at a *virtual* position along the
listener→speaker ray (toward where the speaker appears through the portal) at
the true path distance — so volume falloff follows the path and the sound comes
from the direction you see the speaker in.

No client mod needed — the receiving client just plays positional audio at the
given coordinates.

## Requirements

- Minecraft **1.21.1**, **Fabric Loader ≥ 0.16**
- Simple Voice Chat **1.21.1-2.6.24** (Fabric) — on the server and clients
- Immersive Portals **6.0.6-mc1.21.1** (Fabric) — on the server and clients
- This mod: **server only** is enough. It also loads harmlessly on a client, so
  singleplayer / LAN works.

## Install

Drop the jar in the server's `mods/` folder alongside Simple Voice Chat and
Immersive Portals. No config file: voice ranges are read live from SimpleVC's
server config (`max_voice_distance`, and `whisper_distance` for whispers).

Set the `portal-voice-compat` logger to `DEBUG` to see each portal delivery.

## Building

Needs JDK 21. Dependencies are fetched from Modrinth's maven and Simple Voice
Chat's maven; nothing is vendored.

```bash
JAVA_HOME=<jdk-21> ./gradlew build
```

The jar lands in `build/libs/`.

## Behavior notes

- **Volume is path-correct.** Loudness reflects the full path (speaker → portal →
  you), not just your distance to the portal. The *direction* points at where
  the speaker appears through the portal, matching what you see.
- **Works with Sound Physics Remastered.** That mod (client-side) raycasts from the
  listener to each voice's position for occlusion and reverb. This mod places portal
  voice at the portal opening, in open air in front of the portal, and scales the
  packet's range to keep the volume of the full path, so SPR doesn't treat the voice
  as buried in the wall behind the portal. Nothing extra to install or configure.
- **Same-dimension portals work too.** If a portal links two distant places in one
  dimension, listeners out of direct range but within range through the portal hear
  the speaker. Listeners already in direct range are left to SimpleVC, so nobody
  hears a voice twice.
- **Portals must be usable.** The speaker has to be in front of a valid, visible
  portal. Voice doesn't pass through a portal from behind or through hidden ones.
- **Other plugins are respected.** Cancelled mic events, disabled voice connections
  (sender or listener) and spectator speakers are skipped.
- **Whispering** uses the shorter whisper range, same as vanilla.
- **Group chat stays private:** speakers in a voice group are never forwarded.
- Single hop only: voice goes through one portal, not chains of them. The shortest portal path wins.
- Threading: voice is sent straight from SimpleVC's packet thread. The server
  thread refreshes a snapshot of players and nearby portals twice a second, so
  packets aren't batched into tick-sized bursts. The trade-off: a player who has
  just joined, or just walked up to a portal, can take up to half a second to
  start carrying voice.

## License

MIT. See [LICENSE](LICENSE).
