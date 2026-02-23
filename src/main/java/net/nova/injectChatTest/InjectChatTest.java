package net.nova.injectChatTest;

import io.netty.channel.*;
import net.minecraft.network.chat.LastSeenMessages;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ServerboundChatPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.FilteredText;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.FutureChain;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.commons.lang3.reflect.MethodUtils;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.InvocationTargetException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

public final class InjectChatTest extends JavaPlugin implements Listener {
    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    private void onPlayerJoin(PlayerJoinEvent event) {
        ServerPlayer player = ((CraftPlayer) event.getPlayer()).getHandle();

        injectIntoChannel(player.connection);
    }

    @EventHandler
    private void onPlayerLeave(PlayerQuitEvent event) {
        ServerPlayer player = ((CraftPlayer) event.getPlayer()).getHandle();

        Channel channel = player.connection.connection.channel;
        if (channel.pipeline().context("inject_chat_test") != null)
            player.connection.connection.channel.pipeline().remove("inject_chat_test");
    }

    private void injectIntoChannel(ServerGamePacketListenerImpl connection) {
        Channel channel = connection.connection.channel;

        if (!channel.eventLoop().inEventLoop()) {
            channel.eventLoop().execute(() -> injectIntoChannel(connection));
            return;
        }

        channel.pipeline().names().forEach(getLogger()::info);

        if (channel.pipeline().context("inject_chat_test") != null) return; // already injected
        channel.pipeline().addAfter("decoder", "inject_chat_test", new PacketInjector(connection));
    }

    private static class PacketInjector extends ChannelInboundHandlerAdapter {
        private final ServerGamePacketListenerImpl connection;

        public PacketInjector(ServerGamePacketListenerImpl connection) {
            this.connection = connection;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws InvocationTargetException, NoSuchMethodException, IllegalAccessException {
            if (msg instanceof ServerboundChatPacket packet && packet.message().contains("TEST")) {
                // Unfortunately, we need to do this ugly hack, otherwise signed chat messages get out of sync,
                // causing Chat message validation failure kick, this makes the server aware of the message,
                // but not send em, perfect
                MinecraftServer server = MinecraftServer.getServer();

                if (!server.isStopped()) {
                    Optional<LastSeenMessages> optional = (Optional<LastSeenMessages>) MethodUtils.invokeMethod(connection, true, "unpackAndApplyLastSeen", packet.lastSeenMessages());
                    if (optional.isPresent()) {
                        MethodUtils.invokeMethod(connection, true, "tryHandleChat", packet.message(), false, (Runnable) () -> {
                            PlayerChatMessage signedMessage;
                            try {
                                signedMessage = (PlayerChatMessage) MethodUtils.invokeMethod(connection, true, "getSignedMessage", packet, optional.get());
                            } catch (InvocationTargetException e) {
                                try {
                                    MethodUtils.invokeMethod(connection, true, "handleMessageDecodeFailure", e.getTargetException());
                                } catch (NoSuchMethodException | IllegalAccessException |
                                         InvocationTargetException ex) {
                                    throw new RuntimeException(ex);
                                }
                                return;
                            } catch (NoSuchMethodException | IllegalAccessException e) {
                                throw new RuntimeException(e);
                            }

                            CompletableFuture<FilteredText> completableFuture;
                            try {
                                completableFuture = ((CompletableFuture<FilteredText>) MethodUtils.invokeMethod(connection, true, "filterTextPacket", signedMessage.signedContent())).thenApplyAsync(Function.identity(), server.chatExecutor);
                            } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
                                throw new RuntimeException(e);
                            }

                            FutureChain chatMessageChain;
                            try {
                                chatMessageChain = (FutureChain) FieldUtils.readDeclaredField(connection, "chatMessageChain", true);
                            } catch (IllegalAccessException e) {
                                throw new RuntimeException(e);
                            }
                            chatMessageChain.append(completableFuture, ($) -> {});
                        }, false);
                    }
                }

                // Send our failed sound, lunge is a good one
                ctx.channel().write(new ClientboundSoundPacket(
                        SoundEvents.LUNGE_1, SoundSource.PLAYERS,
                        connection.player.getX(), connection.player.getY(),
                        connection.player.getZ(), 1.0f, 1.0f, 0L
                ));
            } else {
                ctx.fireChannelRead(msg);
            }
        }
    }
}
