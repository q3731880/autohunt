package com.example.autohunt;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;

public class AutoHuntClient implements ClientModInitializer {
    private static boolean autoForward = false;
    private static boolean autoStrafeL = false;
    private static boolean autoStrafeR = false;

    private static int pauseTicks = 0;
    private static boolean pausedByFull = false;
    private static int messageCooldown = 0;

    private static LivingEntity currentMob = null;
    private static ItemEntity currentItem = null;

    private static int mobRetargetTicks = 0;
    private static int mobTicks = 0;
    private static int itemTicks = 0;
    private static int blockedTicks = 0;
    private static int strafeTicks = 0;
    private static int strafeDir = 1;

    private static int ignoreMobId = -1;
    private static int ignoreMobTicks = 0;
    private static int ignoreItemId = -1;
    private static int ignoreItemTicks = 0;

    private static int attackCooldownTicks = 0;

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer("autohunt")
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("1.2.1");
    }

    @Override
    public void onInitializeClient() {
        Config.load();

        InputConstants.Key keyH = InputConstants.getKey("key.keyboard.h");
        InputConstants.Key keyJ = InputConstants.getKey("key.keyboard.j");

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.toggle",
                keyH.getType(),
                keyH.getValue(),
                KeyMapping.Category.GAMEPLAY
        ));

        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.settings",
                keyJ.getType(),
                keyJ.getValue(),
                KeyMapping.Category.GAMEPLAY
        ));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (client.player != null) {
                client.player.sendSystemMessage(Component.literal(
                        "§b[AutoHunt] v" + modVersion() + " 加载成功！H 开关 / J 设置"
                ));
            }
        });

        ClientTickEvents.START_CLIENT_TICK.register(AutoHuntClient::onTick);
    }

    private static void onTick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null || client.level == null) return;

        if (messageCooldown > 0) messageCooldown--;
        if (attackCooldownTicks > 0) attackCooldownTicks--;
        if (ignoreMobTicks > 0) ignoreMobTicks--;
        if (ignoreItemTicks > 0) ignoreItemTicks--;
        if (mobRetargetTicks > 0) mobRetargetTicks--;

        if (client.gui.screen() == null) {
            if (toggleKey != null) {
                while (toggleKey.consumeClick()) {
                    Config.enabled = !Config.enabled;
                    if (!Config.enabled) {
                        stopAutoMovement(client);
                        releaseAttack(client);
                    }
                    Config.save();
                    player.sendSystemMessage(Component.literal(
                            "§b[AutoHunt] " + (Config.enabled ? "§a开启" : "§c关闭")
                    ));
                }
            }
            if (settingsKey != null) {
                while (settingsKey.consumeClick()) {
                    client.gui.setScreen(new ConfigScreen());
                }
            }
        }

        if (client.gui.screen() != null || player.isSpectator() || player.isDeadOrDying()) {
            stopAutoMovement(client);
            releaseAttack(client);
            return;
        }

        if (!Config.enabled) {
            pausedByFull = false;
            stopAutoMovement(client);
            releaseAttack(client);
            return;
        }

        if (pauseTicks > 0) {
            pauseTicks--;
            stopAutoMovement(client);
            releaseAttack(client);
            return;
        }

        boolean manualInput = player.isShiftKeyDown()
                || client.options.keyDown.isDown()
                || (!autoForward && client.options.keyUp.isDown())
                || (!autoStrafeL && client.options.keyLeft.isDown())
                || (!autoStrafeR && client.options.keyRight.isDown());

        if (manualInput) {
            pauseTicks = 10;
            stopAutoMovement(client);
            releaseAttack(client);
            return;
        }

        if (Config.pauseWhenFull && !hasSpace(player)) {
            stopAutoMovement(client);
            releaseAttack(client);
            if (!pausedByFull) {
                pausedByFull = true;
                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal("§c[AutoHunt] 背包已满，暂停。腾出空位后继续。"));
                    messageCooldown = 80;
                }
            }
            return;
        }
        if (pausedByFull && hasSpace(player)) {
            pausedByFull = false;
            player.sendSystemMessage(Component.literal("§a[AutoHunt] 背包有空位，继续。"));
        }

        double r = Config.scanRadius;
        AABB area = player.getBoundingBox().inflate(r, 6.0, r);

        if (currentItem != null && (itemTicks > 80 || !currentItem.isAlive() || currentItem.getItem().isEmpty())) {
            if (currentItem.isAlive()) {
                ignoreItemId = currentItem.getId();
                ignoreItemTicks = 120;
            }
            currentItem = null;
            itemTicks = 0;
            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
        }

        if (currentItem == null || (ignoreItemTicks > 0 && currentItem.getId() == ignoreItemId)) {
            currentItem = pickNearestItem(client, player, area, r);
            itemTicks = 0;
            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
        }

        if (currentItem != null) {
            releaseAttack(client);
            double dist = Math.sqrt(currentItem.distanceToSqr(player));
            if (dist <= 1.0) {
                stopForward(client);
                clearStrafe(client);
                itemTicks++;
                return;
            }
            faceToward(player, currentItem.getX() - player.getX(), 0, currentItem.getZ() - player.getZ());
            setForward(client, true);
            itemTicks++;
            handleObstacle(client, player, true);
            return;
        }

        if (currentMob != null && (mobTicks > 80 || !currentMob.isAlive()
                || currentMob.distanceToSqr(player) > r * r * 1.5)) {
            if (currentMob.isAlive()) {
                ignoreMobId = currentMob.getId();
                ignoreMobTicks = 120;
            }
            currentMob = null;
            mobTicks = 0;
            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
        }

        if (currentMob == null
                || (ignoreMobTicks > 0 && currentMob.getId() == ignoreMobId)
                || (mobRetargetTicks == 0 && currentMob.distanceToSqr(player) > 25.0)) {
            currentMob = pickNearestMob(client, player, area, r);
            mobTicks = 0;
            mobRetargetTicks = 10;
            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
        }

        if (currentMob != null) {
            double dx = currentMob.getX() - player.getX();
            double dy = currentMob.getY() + currentMob.getEyeHeight() * 0.6 - (player.getY() + player.getEyeHeight());
            double dz = currentMob.getZ() - player.getZ();
            double dist = Math.sqrt(currentMob.distanceToSqr(player));

            float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
            faceToward(player, dx, dy, dz);

            if (dist > Config.attackDistance) {
                setForward(client, true);
                releaseAttack(client);
                handleObstacle(client, player, false);
            } else {
                stopForward(client);
                clearStrafe(client);
                float remainingYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
                if (Math.abs(remainingYaw) < 15.0F) {
                    attackMob(client, player, currentMob);
                } else {
                    releaseAttack(client);
                }
            }
            mobTicks++;
            return;
        }

        releaseAttack(client);
        stopAutoMovement(client);
    }

    private static ItemEntity pickNearestItem(Minecraft client, LocalPlayer player, AABB area, double r) {
        if (client.level == null) return null;
        List<ItemEntity> items = client.level.getEntitiesOfClass(
                ItemEntity.class,
                area,
                it -> i
