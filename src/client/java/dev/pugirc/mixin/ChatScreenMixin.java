package dev.pugirc.mixin;

import dev.pugirc.IrcRelay;
import dev.pugirc.gui.ChatImagePreview;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.client.GuiMessage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.ChatScreen;

import java.util.List;

@Mixin(ChatScreen.class)
public class ChatScreenMixin {

    @Inject(method = "handleChatInput", at = @At("HEAD"), cancellable = true)
    private void onSendMessage(String chatText, boolean addToHistory, CallbackInfo ci) {
        IrcRelay relay = IrcRelay.getInstance();
        if (relay != null && relay.isEnabled() && relay.isIrcMode()) {
            if (!chatText.startsWith("/")) {
                if (relay.handleOutgoingChat(chatText)) {
                    Minecraft.getInstance().setScreen(null);
                    ci.cancel();
                }
            }
        }
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void onRender(GuiGraphics context, int mouseX, int mouseY, float delta, CallbackInfo ci) {
        pugirc$renderChatImagePreview(context, mouseX, mouseY);
    }

    @Unique
    private void pugirc$renderChatImagePreview(GuiGraphics context, int mouseX, int mouseY) {
        try {
            Minecraft mc = Minecraft.getInstance();
            ChatImagePreview preview = ChatImagePreview.getInstance();
            if (mc.gui == null) { preview.releaseIfNotHovering(null); return; }

            ChatHudAccessor chatHud = (ChatHudAccessor) mc.gui.getChat();
            List<GuiMessage.Line> visible = chatHud.getVisibleMessages();
            if (visible == null || visible.isEmpty()) { preview.releaseIfNotHovering(null); return; }

            double chatX = chatHud.invokeToChatLineX(mouseX);
            double chatY = chatHud.invokeToChatLineY(mouseY);
            int lineIndex = chatHud.invokeGetMessageLineIndex(chatX, chatY);
            if (lineIndex < 0 || lineIndex >= visible.size()) { preview.releaseIfNotHovering(null); return; }

            GuiMessage.Line hoveredLine = visible.get(lineIndex);
            if (hoveredLine == null) { preview.releaseIfNotHovering(null); return; }

            int hoveredTick = hoveredLine.addedTime();
            List<GuiMessage> allMessages = chatHud.getMessages();
            String messageText = null;
            for (GuiMessage msg : allMessages) {
                if (msg.addedTime() == hoveredTick) {
                    messageText = msg.content().getString();
                    break;
                }
            }
            if (messageText == null || messageText.isEmpty()) { preview.releaseIfNotHovering(null); return; }

            List<String> imageUrls = ChatImagePreview.extractImageUrls(messageText);
            if (imageUrls.isEmpty()) { preview.releaseIfNotHovering(null); return; }

            String imageUrl = imageUrls.get(0);
            preview.releaseIfNotHovering(imageUrl);
            preview.ensureLoaded(imageUrl);
            preview.renderPreview(context, imageUrl, mouseX, mouseY);
        } catch (Exception ignored) {}
    }
}
