package io.github.livinglive234.portalvoice;

import de.maxhenkel.voicechat.api.Position;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.packets.LocationalSoundPacket;
import de.maxhenkel.voicechat.api.packets.MicrophonePacket;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qouteall.imm_ptl.core.portal.Portal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Makes Simple Voice Chat proximity voice audible through Immersive Portals portals.
 *
 * <p>Simple Voice Chat only delivers proximity voice within one dimension, and only
 * by straight-line distance. This plugin observes each microphone packet without
 * cancelling it (so vanilla routing is untouched) and additionally sends a
 * {@link LocationalSoundPacket} to listeners who are within range <em>through a
 * portal</em> but not directly. That includes listeners in another dimension and
 * listeners in the same dimension whose direct distance is out of range.</p>
 *
 * <p>The packet is positioned at the portal window on the ray from the listener toward
 * where the speaker appears, so panning matches what the listener sees, and its range
 * is scaled so the volume follows the true path length. The position is in open air,
 * which keeps client-side occlusion mods such as Sound Physics Remastered from muffling
 * the voice as if it were inside a wall. No client mod is needed.</p>
 *
 * <p><b>Threading:</b> Simple Voice Chat fires mic events on its own packet thread, and
 * packets are sent from there directly. Queueing each one onto the server thread would
 * deliver them in tick-sized bursts, which sounds like random pops. Instead the server
 * thread refreshes an immutable {@link Snapshot} of players and nearby portals a couple
 * of times a second, and the voice thread only reads it.</p>
 */
public class PortalVoiceCompat implements ModInitializer, VoicechatPlugin {
    public static final String MOD_ID = "portal-voice-compat";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final int REFRESH_INTERVAL_TICKS = 10;
    // Speakers may walk a few blocks between refreshes, so search a bit past voice range.
    private static final double PORTAL_SEARCH_MARGIN = 8;

    /**
     * Immutable copy of the player state the voice thread needs. Live {@link ServerPlayer}
     * objects belong to the server thread: after a respawn an old one can linger, and its
     * fields change under the voice thread's feet.
     */
    private record PlayerState(UUID uuid, String name, ResourceKey<Level> dimension, Vec3 pos, boolean spectator) {
        static PlayerState of(ServerPlayer player) {
            return new PlayerState(player.getUUID(), player.getGameProfile().getName(),
                    player.level().dimension(), player.position(), player.isSpectator());
        }
    }

    /** A player standing near at least one portal, with those portals. */
    private record Speaker(PlayerState state, List<Portal> portals) {
    }

    private record Snapshot(List<PlayerState> players, Map<UUID, Speaker> speakersNearPortals) {
        static final Snapshot EMPTY = new Snapshot(List.of(), Map.of());
    }

    // Static because Fabric creates a separate instance per entrypoint (main, voicechat)
    // and the tick handler and the voice handler live on different ones.
    private static volatile VoicechatServerApi voicechatApi;
    private static volatile Snapshot snapshot = Snapshot.EMPTY;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(s -> LOGGER.info("Server started, portal-aware voice active"));
        ServerLifecycleEvents.SERVER_STOPPED.register(s -> snapshot = Snapshot.EMPTY);
        ServerTickEvents.END_SERVER_TICK.register(s -> {
            if (s.getTickCount() % REFRESH_INTERVAL_TICKS == 0) {
                refreshSnapshot(s);
            }
        });
    }

    /** Server thread: capture players and the portals near each of them. */
    private static void refreshSnapshot(MinecraftServer srv) {
        VoicechatServerApi api = voicechatApi;
        if (api == null) {
            return;
        }
        double radius = api.getVoiceChatDistance() + PORTAL_SEARCH_MARGIN;
        List<PlayerState> players = new ArrayList<>();
        Map<UUID, Speaker> speakers = new HashMap<>();
        for (ServerPlayer player : srv.getPlayerList().getPlayers()) {
            PlayerState state = PlayerState.of(player);
            players.add(state);
            List<Portal> portals = PortalVoiceHelper.voicePortalsNear(player, radius);
            if (!portals.isEmpty()) {
                speakers.put(state.uuid(), new Speaker(state, portals));
            }
        }
        snapshot = new Snapshot(List.copyOf(players), Map.copyOf(speakers));
    }

    @Override
    public String getPluginId() {
        return MOD_ID;
    }

    @Override
    public void initialize(VoicechatApi api) {
        if (api instanceof VoicechatServerApi serverApi) {
            voicechatApi = serverApi;
            LOGGER.info("Hooked into Simple Voice Chat server API");
        }
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(MicrophonePacketEvent.class, this::onMicrophonePacket);
    }

    /**
     * Runs on Simple Voice Chat's packet thread for every mic packet, and sends portal
     * voice from there. Only reads the snapshot and portal geometry, never world state.
     */
    private void onMicrophonePacket(MicrophonePacketEvent event) {
        VoicechatServerApi api = voicechatApi;
        if (api == null) {
            return;
        }

        // Respect other plugins that silenced this packet.
        if (event.isCancelled()) {
            return;
        }

        VoicechatConnection senderConn = event.getSenderConnection();
        if (senderConn == null || !senderConn.isConnected() || senderConn.isDisabled()) {
            return;
        }

        // Group chat is private: vanilla never delivers it as proximity voice.
        if (senderConn.isInGroup()) {
            return;
        }

        if (!(event.getPacket() instanceof MicrophonePacket micPacket)) {
            return;
        }

        // Most speakers are nowhere near a portal, so this is usually the whole cost.
        Snapshot snap = snapshot;
        Speaker speaker = snap.speakersNearPortals().get(senderConn.getPlayer().getUuid());
        if (speaker == null || speaker.state().spectator()) {
            return;
        }

        routeThroughPortals(api, snap, speaker, micPacket);
    }

    private static void routeThroughPortals(VoicechatServerApi api, Snapshot snap, Speaker speaker,
                                     MicrophonePacket micPacket) {
        PlayerState sender = speaker.state();
        double voiceDistance = api.getVoiceChatDistance();
        double maxRange = micPacket.isWhispering()
                ? resolveWhisperDistance(api, voiceDistance)
                : voiceDistance;

        Vec3 senderPos = sender.pos();
        for (PlayerState receiver : snap.players()) {
            if (receiver.uuid().equals(sender.uuid())) {
                continue;
            }

            // Vanilla already delivers to same-dimension listeners within direct range.
            if (receiver.dimension().equals(sender.dimension())
                    && receiver.pos().distanceTo(senderPos) <= maxRange) {
                continue;
            }

            VoicechatConnection receiverConn = api.getConnectionOf(receiver.uuid());
            if (receiverConn == null || !receiverConn.isConnected() || receiverConn.isDisabled()) {
                continue;
            }

            PortalVoiceHelper.PortalRoute route = PortalVoiceHelper.findBestRoute(
                    speaker.portals(), senderPos, receiver.dimension(), receiver.pos(), maxRange);
            if (route == null) {
                continue;
            }

            try {
                // Built from the mic packet so sender, sequence number, channel and audio
                // carry over. Range is set explicitly: the default conversion would use
                // the normal voice distance, and the route picks one matching its position.
                Vec3 pos = route.soundPos();
                Position position = api.createPosition(pos.x, pos.y, pos.z);
                LocationalSoundPacket soundPacket = micPacket.locationalSoundPacketBuilder()
                        .position(position)
                        .distance((float) route.soundRange())
                        .build();
                api.sendLocationalSoundPacketTo(receiverConn, soundPacket);

                LOGGER.debug("{} -> {} via portal, path {} blocks", sender.name(), receiver.name(), route.distance());
            } catch (Exception e) {
                LOGGER.debug("Failed to send portal voice to {}", receiver.name(), e);
            }
        }
    }

    /** Mirrors vanilla: {@code whisper_distance} below 0 means "use the voice distance". */
    private static double resolveWhisperDistance(VoicechatServerApi api, double voiceDistance) {
        try {
            if (api.getServerConfig().hasKey("whisper_distance")) {
                double whisperDistance = api.getServerConfig().getDouble("whisper_distance", voiceDistance);
                return whisperDistance < 0 ? voiceDistance : whisperDistance;
            }
        } catch (Exception e) {
            LOGGER.debug("Could not read whisper_distance config", e);
        }
        return voiceDistance;
    }
}
