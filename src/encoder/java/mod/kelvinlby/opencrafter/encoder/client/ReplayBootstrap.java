package mod.kelvinlby.opencrafter.encoder.client;

import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import mod.kelvinlby.opencrafter.encoder.EncoderLog;
import mod.kelvinlby.opencrafter.encoder.config.EncodeConfig;
import mod.kelvinlby.opencrafter.encoder.config.Job;
import mod.kelvinlby.opencrafter.encoder.format.McrecHeader;
import mod.kelvinlby.opencrafter.encoder.format.Phase;
import mod.kelvinlby.opencrafter.encoder.format.Rec;
import mod.kelvinlby.opencrafter.encoder.mixin.MinecraftAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.LevelLoadTracker;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.world.entity.HumanoidArm;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.UUID;

/** Handles fake server connection setup, synthetic login, world-load pumping, and S2C delivery. */
final class ReplayBootstrap {
	private final Minecraft minecraft;
	private final Job job;
	private final EncodeConfig config;
	private final McrecHeader header;
	private final ReplayConnection connection;

	ReplayBootstrap(Minecraft minecraft, Job job, McrecHeader header, ReplayConnection connection) {
		this.minecraft = minecraft;
		this.job = job;
		this.config = job.config();
		this.header = header;
		this.connection = connection;
	}

	void connect() {
		ServerData server = new ServerData(job.name(), "replay", ServerData.Type.OTHER);
		minecraft.gui.setScreen(new GenericMessageScreen(Component.literal("Replaying " + job.name())));
		connection.initiateServerboundPlayConnection("replay", 25565, LoginProtocols.SERVERBOUND, LoginProtocols.CLIENTBOUND,
			new ClientHandshakePacketListenerImpl(connection, minecraft, server, null, false, null, status -> {
			}, new LevelLoadTracker(), null), false);
		((MinecraftAccessor) minecraft).openCrafterEncoder$setPendingConnection(connection);
		EncoderLog.LOGGER.info("Replaying {} ({} by {}, {})", job.name(), header.minecraftVersion(), header.playerName(), job.recording());
	}

	/** Feeds the recording up to where its client had loaded the world; returns true once this client is also loaded. */
	boolean pumpLoading(RecordFeed feed) {
		try {
			if (feed.loadedMicros() < 0) {
				feed.load(this::receive, connection::chunks);
			}
		} catch (IOException e) {
			throw new ReplayException("Could not read " + job.recording(), e);
		}
		return clientLoaded();
	}

	void receive(Rec rec) {
		if (rec.phase() == Phase.HANDSHAKING || rec.phase() == Phase.STATUS) {
			return;
		}
		if (rec.phase() != Phase.LOGIN && listenerProtocol() == ConnectionProtocol.LOGIN) {
			connection.receive(syntheticLoginFinished());
		}
		connection.receive(rec.data());
		enforceProfileMainHand(minecraft.player);
	}

	void enforceProfileMainHand(@Nullable LocalPlayer player) {
		if (!config.useProfileMainHand || player == null) {
			return;
		}
		HumanoidArm desired = minecraft.options.mainHand().get();
		if (player.getMainArm() != desired) {
			player.setMainArm(desired);
		}
	}

	private @Nullable ConnectionProtocol listenerProtocol() {
		PacketListener listener = connection.getPacketListener();
		return listener == null ? null : listener.protocol();
	}

	/** Recordings without a login phase (the 26.3 recorder starts at configuration) get the player's login made up. */
	private byte[] syntheticLoginFinished() {
		UUID uuid = header.playerUuid().isEmpty() ? UUID.nameUUIDFromBytes(header.playerName().getBytes()) : UUID.fromString(header.playerUuid());
		ClientboundLoginFinishedPacket packet = new ClientboundLoginFinishedPacket(new GameProfile(uuid, header.playerName()), uuid);
		ByteBuf buf = Unpooled.buffer();
		LoginProtocols.CLIENTBOUND.codec().encode(new FriendlyByteBuf(buf), packet);
		return ByteBufUtil.getBytes(buf);
	}

	private boolean clientLoaded() {
		ClientPacketListener listener = minecraft.getConnection();
		return minecraft.player != null && listener != null && listener.hasClientLoaded() && noLoadingScreen();
	}

	/**
	 * No connecting or level-loading screen covers the world any more. Any other screen counts as
	 * loaded: a player who joins dead sees the death screen, and a server may open a dialog right
	 * at join; both stay until the recorded client closes them, which is replayed while playing.
	 */
	private boolean noLoadingScreen() {
		Screen screen = minecraft.gui.screen();
		return !(screen instanceof GenericMessageScreen || screen instanceof LevelLoadingScreen || screen instanceof ProgressScreen
			|| screen instanceof ConnectScreen || screen instanceof DisconnectedScreen);
	}
}
