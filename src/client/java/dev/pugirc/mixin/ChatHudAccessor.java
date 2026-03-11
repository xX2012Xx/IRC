package dev.pugirc.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;
import net.minecraft.client.GuiMessage;
import net.minecraft.client.gui.components.ChatComponent;

@Mixin(ChatComponent.class)
public interface ChatHudAccessor {
    @Accessor("allMessages")
    List<GuiMessage> getMessages();

    @Accessor("trimmedMessages")
    List<GuiMessage.Line> getVisibleMessages();

    @Invoker("screenToChatX")
    double invokeToChatLineX(double x);

    @Invoker("screenToChatY")
    double invokeToChatLineY(double y);

    @Invoker("getMessageLineIndexAt")
    int invokeGetMessageLineIndex(double chatLineX, double chatLineY);
}
