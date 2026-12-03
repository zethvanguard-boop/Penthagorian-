package com.penthagorian;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.network.PacketByteBuf;
import org.lwjgl.glfw.GLFW;

public class PenthagorianFireClient implements ClientModInitializer {

    static KeyBinding key(String name, int code) {
        return KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.penthagorianfire." + name, InputUtil.Type.KEYSYM, code, "category.penthagorianfire"));
    }

    static void send(int id) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeInt(id);
        ClientPlayNetworking.send(PenthagorianFire.ABILITY_PACKET, buf);
    }

    @Override
    public void onInitializeClient() {
        KeyBinding flight = key("flight", GLFW.GLFW_KEY_F);
        KeyBinding blast = key("blast", GLFW.GLFW_KEY_X);
        KeyBinding beam = key("beam", GLFW.GLFW_KEY_C);
        KeyBinding meteor = key("meteor", GLFW.GLFW_KEY_R);
        KeyBinding transform = key("transform", GLFW.GLFW_KEY_V);

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) return;
            while (flight.wasPressed()) send(0);
            while (blast.wasPressed()) send(1);
            while (beam.wasPressed()) send(2);
            while (meteor.wasPressed()) send(3);
            while (transform.wasPressed()) send(4);
        });
    }
}
