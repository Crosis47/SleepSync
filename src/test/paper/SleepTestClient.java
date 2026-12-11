import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.geysermc.geyser.platform.spigot.shaded.net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.event.session.DisconnectedEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.factory.ClientNetworkSessionFactory;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundBossEventPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.ClientboundSetTitleTextPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundPlayerLoadedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundAcceptTeleportationPacket;

class SleepTestClient {
    public static void main(String[] args) throws Exception {
        CountDownLatch disconnected = new CountDownLatch(1);
        var session = ClientNetworkSessionFactory.factory()
            .setAddress("127.0.0.1", Integer.parseInt(args[0]))
            .setProtocol(new MinecraftProtocol(args[1])).create();
        session.addListener(new SessionAdapter() {
            @Override
            public void packetReceived(Session session, Packet packet) {
                if (packet instanceof ClientboundPlayerPositionPacket position) {
                    var point = position.getPosition();
                    session.send(new ServerboundAcceptTeleportationPacket(position.getId(), point.getX(),
                        point.getY(), point.getZ(), position.getYRot(), position.getXRot()));
                    session.send(ServerboundPlayerLoadedPacket.INSTANCE);
                } else if (packet instanceof ClientboundSystemChatPacket chat && !chat.isOverlay()) {
                    System.out.println("CHAT " + PlainTextComponentSerializer.plainText().serialize(chat.getContent()));
                } else if (packet instanceof ClientboundSetTitleTextPacket title) {
                    System.out.println("TITLE " + PlainTextComponentSerializer.plainText().serialize(title.getText()));
                } else if (packet instanceof ClientboundBossEventPacket bar) {
                    String title = bar.getTitle() == null ? "" : PlainTextComponentSerializer.plainText().serialize(bar.getTitle());
                    System.out.println("BOSS " + bar.getAction() + " " + bar.getUuid() + " " + bar.getHealth() + " " + title);
                }
            }

            @Override
            public void disconnected(DisconnectedEvent event) {
                System.out.println(event.getReason());
                if (event.getCause() != null) event.getCause().printStackTrace();
                disconnected.countDown();
            }
        });
        session.connect(true);
        disconnected.await(120, TimeUnit.SECONDS);
        System.exit(0);
    }
}

