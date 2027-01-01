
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
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.AABB;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

/**
 * AutoHunt v1.2.6
 * Author: q3731880
 *
 * 保留：自动寻怪、自动攻击、自动拾取、绕障碍、满包暂停、
 * H 开关、J 设置界面、配置保存。
 */
public class AutoHuntClient implements ClientModInitializer {

    private static boolean autoForward;
    private static boolean autoStrafeL;
    private static boolean autoStrafeR;

    private static int pauseTicks;
    private static boolean pausedByFull;
    private static int messageCooldown;
    private static int attackCooldownTicks;

    private static LivingEntity currentMob;
    private static ItemEntity currentItem;

    private static int mobTicks;
    private static int itemTicks;
    private static int mobScanCooldownTicks;
    private static int itemScanCooldownTicks;
    private static int blockedTicks;
    private static int strafeTicks;
    private static int strafeDir = 1;

    private static int ignoreMobId = -1;
    private static int ignoreMobTicks;
    private static int ignoreItemId = -1;
    private static int ignoreItemTicks;

    // 最近一次由辅助实际攻击的目标，用于确认击杀归属。
    private static int lastAttackedMobId = -1;
    private static int lastAttackedMobTicks;

    // 自己击杀位置附近的掉落物追踪。
    private static double lootX;
    private static double lootY;
    private static double lootZ;
    private static int lootTicks;
    private static boolean lootAvailable;

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;

    private static String modVersion() {
        return FabricLoader.getInstance()
                .getModContainer("autohunt")
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("1.2.6");
    }

    @Override
    public void onInitializeClient() {
        Config.load();

        InputConstants.Key h = InputConstants.getKey("key.keyboard.h");
        InputConstants.Key j = InputConstants.getKey("key.keyboard.j");

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.toggle",
                h.getType(),
                h.getValue(),
                KeyMapping.Category.GAMEPLAY));

        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.settings",
                j.getType(),
                j.getValue(),
                KeyMapping.Category.GAMEPLAY));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            resetState(client);
            if (client.player != null) {
                client.player.sendSystemMessage(Component.literal(
                        "§b[AutoHunt] v" + modVersion()
                                + " 加载成功！H 开关 / J 设置"));
            }
        });

        ClientPlayConnectionEvents.DISCONNECT.register(
                (handler, client) -> resetState(client));

        ClientTickEvents.START_CLIENT_TICK.register(AutoHuntClient::onTick);
    }

    private static void resetState(Minecraft client) {
        stopAutoMovement(client);
        clearTargets();

        pauseTicks = 0;
        pausedByFull = false;
        messageCooldown = 0;
        attackCooldownTicks = 0;

        ignoreMobTicks = 0;
        ignoreItemTicks = 0;

        lootTicks = 0;
        lootAvailable = false;

        lastAttackedMobId = -1;
        lastAttackedMobTicks = 0;
    }

    private static void onTick(Minecraft client) {
        LocalPlayer player = client.player;

        if (player == null || client.level == null) {
            stopAutoMovement(client);
            clearTargets();
            return;
        }

        if (messageCooldown > 0) messageCooldown--;
        if (attackCooldownTicks > 0) attackCooldownTicks--;
        if (ignoreMobTicks > 0) ignoreMobTicks--;
        if (ignoreItemTicks > 0) ignoreItemTicks--;
        if (mobScanCooldownTicks > 0) mobScanCooldownTicks--;
        if (itemScanCooldownTicks > 0) itemScanCooldownTicks--;
        if (lootTicks > 0) lootTicks--;
        if (lastAttackedMobTicks > 0) lastAttackedMobTicks--;

        if (lootTicks <= 0) lootAvailable = false;

        if (client.gui.screen() == null) {
            while (toggleKey != null && toggleKey.consumeClick()) {
                Config.enabled = !Config.enabled;

                if (!Config.enabled) resetState(client);

                Config.save();
                player.sendSystemMessage(Component.literal(
                        "§b[AutoHunt] "
                                + (Config.enabled ? "§a开启" : "§c关闭")));
            }

            while (settingsKey != null && settingsKey.consumeClick()) {
                client.gui.setScreen(new ConfigScreen());
            }
        }

        if (client.gui.screen() != null
                || player.isSpectator()
                || player.isDeadOrDying()) {
            stopAutoMovement(client);
            return;
        }

        if (!Config.enabled) {
            stopAutoMovement(client);
            clearTargets();
            pausedByFull = false;
            return;
        }

        if (pauseTicks > 0) {
            pauseTicks--;
            stopAutoMovement(client);
            return;
        }

        // 玩家手动移动时让出控制权，不干扰手动疾跑和攻击。
        boolean manualInput = player.isShiftKeyDown()
                || client.options.keyDown.isDown()
                || (!autoForward && client.options.keyUp.isDown())
                || (!autoStrafeL && client.options.keyLeft.isDown())
                || (!autoStrafeR && client.options.keyRight.isDown());

        if (manualInput) {
            pauseTicks = 10;
            stopAutoMovement(client);
            return;
        }

        if (Config.pauseWhenFull && !hasSpace(player)) {
            stopAutoMovement(client);

            if (!pausedByFull) {
                pausedByFull = true;

                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal(
                            "§c[AutoHunt] 背包已满，暂停。腾出空位后继续。"));
                    messageCooldown = 80;
                }
            }
            return;
        }

        if (pausedByFull) {
            pausedByFull = false;
            player.sendSystemMessage(Component.literal(
                    "§a[AutoHunt] 背包有空位，继续。"));
        }

        double radius = Config.scanRadius;
        AABB area = player.getBoundingBox().inflate(radius, 6.0, radius);

        // 清理失效目标。目标死亡时记录自己造成击杀的区域。
        if (currentMob != null
                && (!currentMob.isAlive()
                || currentMob.isRemoved()
                || currentMob.distanceToSqr(player) > radius * radius * 1.5
                || mobTicks > 100)) {

            rememberKillIfOwned(player, currentMob);

            if (currentMob.isAlive()) {
                ignoreMobId = currentMob.getId();
                ignoreMobTicks = 35;
            }

            currentMob = null;
            mobTicks = 0;
            mobScanCooldownTicks = 0;
            resetNavigation(client);
        }

        // 优先寻怪，避免附近大量掉落物拖慢战斗。
        if (currentMob == null && mobScanCooldownTicks == 0) {
            currentMob = pickNearestMob(client, player, area, radius);
            mobScanCooldownTicks = currentMob == null ? 2 : 3;

            if (currentMob != null) {
                mobTicks = 0;
                resetNavigation(client);
            }
        }

        if (currentMob != null) {
            currentItem = null;
            itemTicks = 0;
            itemScanCooldownTicks = 0;

            double dx = currentMob.getX() - player.getX();
            double dy = currentMob.getY()
                    + currentMob.getEyeHeight() * 0.6
                    - (player.getY() + player.getEyeHeight());
            double dz = currentMob.getZ() - player.getZ();

            double dist = Math.sqrt(currentMob.distanceToSqr(player));
            float targetYaw = (float)
                    (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);

            faceToward(player, dx, dy, dz);

            if (dist > Config.attackDistance) {
                setForward(client, true);
                handleObstacle(client, player, false);
            } else {
                stopForward(client);
                clearStrafe(client);
                blockedTicks = 0;
                strafeTicks = 0;

                float remainingYaw =
                        Mth.wrapDegrees(targetYaw - player.getYRot());

                if (Math.abs(remainingYaw) < 15.0F) {
                    attackMob(client, player, currentMob);
                }
            }

            mobTicks++;
            return;
        }

        stopAutoMovement(client);

        if (currentItem != null
                && (!currentItem.isAlive()
                || currentItem.getItem().isEmpty()
                || itemTicks > 120
                || !isEligibleDrop(currentItem))) {

            if (currentItem.isAlive()) {
                ignoreItemId = currentItem.getId();
                ignoreItemTicks = 30;
            }

            currentItem = null;
            itemTicks = 0;
            itemScanCooldownTicks = 0;
            resetNavigation(client);
        }

        if (currentItem == null && itemScanCooldownTicks == 0) {
            currentItem = lootAvailable
                    ? pickEligibleItem(client, player, area, radius)
                    : null;

            itemScanCooldownTicks = currentItem == null ? 3 : 2;

            if (currentItem != null) {
                itemTicks = 0;
                resetNavigation(client);
            }
        }

        if (currentItem != null) {
            double dist = Math.sqrt(currentItem.distanceToSqr(player));

            // 靠近后保持不动，给游戏正常拾取判定留出时间。
            if (dist <= 1.0) {
                stopAutoMovement(client);
                itemTicks++;
                return;
            }

            faceToward(player,
                    currentItem.getX() - player.getX(),
                    0,
                    currentItem.getZ() - player.getZ());

            setForward(client, true);
            handleObstacle(client, player, true);
            itemTicks++;
        }
    }

    private static void rememberKillIfOwned(
            LocalPlayer player, LivingEntity target) {

        if (target == null || target.isAlive()) return;

        // 优先使用目标最后受伤来源确认击杀。
        boolean owned = target.getLastHurtByMob() == player;

        // 部分服务端不会可靠同步最后受伤来源；
        // 如果辅助最近确实攻击过这个目标，也允许记录。
        if (!owned
                && lastAttackedMobId == target.getId()
                && lastAttackedMobTicks > 0) {
            owned = true;
        }

        if (!owned) return;

        lootX = target.getX();
        lootY = target.getY();
        lootZ = target.getZ();

        // 延长拾取窗口，避免掉落物生成稍慢时错过。
        lootTicks = 240;
        lootAvailable = true;

        lastAttackedMobId = -1;
        lastAttackedMobTicks = 0;
    }

    private static boolean isEligibleDrop(ItemEntity item) {
        if (!lootAvailable || item == null || !item.isAlive()) {
            return false;
        }

        double dx = item.getX() - lootX;
        double dy = item.getY() - lootY;
        double dz = item.getZ() - lootZ;

        // 只追踪自己刚击杀位置附近的物品，降低误捡他人掉落物。
        return dx * dx + dy * dy + dz * dz <= 36.0;
    }

    private static ItemEntity pickEligibleItem(
            Minecraft client,
            LocalPlayer player,
            AABB area,
            double radius) {

        if (client.level == null || !lootAvailable) return null;

        List<ItemEntity> items = client.level.getEntitiesOfClass(
                ItemEntity.class,
                area,
                item -> item.isAlive()
                        && !item.getItem().isEmpty()
                        && !(ignoreItemTicks > 0
                        && item.getId() == ignoreItemId)
                        && item.distanceToSqr(player) <= radius * radius
                        && isEligibleDrop(item));

        ItemEntity nearest = null;
        double nearestDistance = Double.MAX_VALUE;

        for (ItemEntity item : items) {
            double distance = item.distanceToSqr(player);

            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = item;
            }
        }

        return nearest;
    }

    private static LivingEntity pickNearestMob(
            Minecraft client,
            LocalPlayer player,
            AABB area,
            double radius) {

        if (client.level == null) return null;

        List<Monster> mobs = client.level.getEntitiesOfClass(
                Monster.class,
                area,
                mob -> mob.isAlive()
                        && !mob.isSpectator()
                        && !(ignoreMobTicks > 0
                        && mob.getId() == ignoreMobId)
                        && mob.distanceToSqr(player) <= radius * radius);

        LivingEntity nearest = null;
        double nearestDistance = Double.MAX_VALUE;

        for (Monster mob : mobs) {
            double distance = mob.distanceToSqr(player);

            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = mob;
            }
        }

        return nearest;
    }

    private static boolean hasCollision(LocalPlayer player, BlockPos pos) {
        return !player.level().getBlockState(pos)
                .getCollisionShape(player.level(), pos).isEmpty();
    }

    private static boolean safeAhead(LocalPlayer player, int side) {
        double yaw = Math.toRadians(player.getYRot());
        double fx = -Math.sin(yaw);
        double fz = Math.cos(yaw);
        double rx = Math.cos(yaw);
        double rz = Math.sin(yaw);

        int x = Mth.floor(
                player.getX() + fx * 0.85 + rx * side * 0.55);
        int z = Mth.floor(
                player.getZ() + fz * 0.85 + rz * side * 0.55);
        int y = Mth.floor(player.getY());

        BlockPos feet = new BlockPos(x, y, z);

        return !hasCollision(player, feet)
                && !hasCollision(player, feet.above())
                && hasCollision(player, feet.below());
    }

    private static void handleObstacle(
            Minecraft client,
            LocalPlayer player,
            boolean forItem) {

        boolean forwardSafe = safeAhead(player, 0);
        boolean colliding = player.horizontalCollision && player.onGround();

        if (!forwardSafe) {
            stopForward(client);
            blockedTicks++;

            boolean leftSafe = safeAhead(player, -1);
            boolean rightSafe = safeAhead(player, 1);

            if (strafeTicks <= 0) {
                if (leftSafe || rightSafe) {
                    strafeDir = leftSafe && rightSafe
                            ? -strafeDir
                            : (rightSafe ? 1 : -1);
                    strafeTicks = 10;
                } else {
                    clearStrafe(client);
                    strafeTicks = 0;
                }
            }
        } else if (colliding) {
            blockedTicks++;

            if (strafeTicks <= 0 && blockedTicks >= 6) {
                boolean leftSafe = safeAhead(player, -1);
                boolean rightSafe = safeAhead(player, 1);

                if (leftSafe || rightSafe) {
                    strafeDir = leftSafe && rightSafe
                            ? -strafeDir
                            : (rightSafe ? 1 : -1);
                    strafeTicks = 10;
                }

                blockedTicks = 0;
            }
        } else {
            blockedTicks = Math.max(0, blockedTicks - 1);
        }

        if (blockedTicks >= 25) {
            if (forItem && currentItem != null) {
                ignoreItemId = currentItem.getId();
                ignoreItemTicks = 30;
                currentItem = null;
                itemTicks = 0;
                itemScanCooldownTicks = 0;
            } else if (currentMob != null) {
                ignoreMobId = currentMob.getId();
                ignoreMobTicks = 25;
                currentMob = null;
                mobTicks = 0;
                mobScanCooldownTicks = 0;
            }

            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
            stopForward(client);
            return;
        }

        if (strafeTicks > 0) {
            strafeTicks--;
            setStrafe(client, strafeDir);
        } else {
            clearStrafe(client);
        }
    }

    private static void attackMob(
            Minecraft client,
            LocalPlayer player,
            LivingEntity target) {

        if (target == null || !target.isAlive() || client.gameMode == null) {
            return;
        }

        if (attackCooldownTicks > 0) return;
        if (player.getAttackStrengthScale(0.5F) < 0.9F) return;

        client.gameMode.attack(player, target);
        player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);

        lastAttackedMobId = target.getId();
        lastAttackedMobTicks = 80;

        attackCooldownTicks = Math.max(1, Config.attackInterval);
    }

    private static void faceToward(
            LocalPlayer player,
            double dx,
            double dy,
            double dz) {

        double horizontalSq = dx * dx + dz * dz;

        float yaw = (float)
                (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);

        float deltaYaw = Mth.wrapDegrees(yaw - player.getYRot());

        player.setYRot(player.getYRot()
                + Mth.clamp(deltaYaw, -24.0F, 24.0F));

        if (horizontalSq > 0.01) {
            float pitch = (float) -Math.toDegrees(
                    Math.atan2(dy, Math.sqrt(horizontalSq)));

            float deltaPitch = Mth.wrapDegrees(pitch - player.getXRot());

            player.setXRot(player.getXRot()
                    + Mth.clamp(deltaPitch, -12.0F, 12.0F));
        }
    }

    private static void setForward(Minecraft client, boolean forward) {
        if (forward) {
            if (!autoForward) {
                client.options.keyUp.setDown(true);
                autoForward = true;
            }
        } else {
            stopForward(client);
        }
    }

    private static void stopForward(Minecraft client) {
        if (autoForward) {
            client.options.keyUp.setDown(false);
            autoForward = false;
        }

        // 关键修复：不再强制关闭 keySprint，避免破坏玩家正常疾跑。
    }

    private static void setStrafe(Minecraft client, int dir) {
        clearStrafe(client);

        if (dir > 0) {
            client.options.keyRight.setDown(true);
            autoStrafeR = true;
        } else {
            client.options.keyLeft.setDown(true);
            autoStrafeL = true;
        }
    }

    private static void clearStrafe(Minecraft client) {
        if (autoStrafeL) {
            client.options.keyLeft.setDown(false);
            autoStrafeL = false;
        }

        if (autoStrafeR) {
            client.options.keyRight.setDown(false);
            autoStrafeR = false;
        }
    }

    private static void stopAutoMovement(Minecraft client) {
        stopForward(client);
        clearStrafe(client);
    }

    private static void resetNavigation(Minecraft client) {
        blockedTicks = 0;
        strafeTicks = 0;
        clearStrafe(client);
    }

    private static void clearTargets() {
        currentMob = null;
        currentItem = null;

        mobTicks = 0;
        itemTicks = 0;

        mobScanCooldownTicks = 0;
        itemScanCooldownTicks = 0;

        blockedTicks = 0;
        strafeTicks = 0;
    }

    private static boolean hasSpace(LocalPlayer player) {
        var inventory = player.getInventory();
        int size = Math.min(inventory.getContainerSize(), 36);

        for (int i = 0; i < size; i++) {
            ItemStack stack = inventory.getItem(i);

            if (stack.isEmpty()
                    || stack.getCount() < stack.getMaxStackSize()) {
                return true;
            }
        }

        return false;
    }

    public static class Config {
        public static boolean enabled = false;
        public static double scanRadius = 16.0;
        public static double attackDistance = 2.8;
        public static int attackInterval = 12;
        public static boolean pauseWhenFull = true;

        private static Path path() {
            return FabricLoader.getInstance()
                    .getConfigDir()
                    .resolve("autohunt.properties");
        }

        public static void load() {
            Path path = path();
            if (!Files.exists(path)) return;

            Properties properties = new Properties();

            try (InputStream in = Files.newInputStream(path)) {
                properties.load(in);

                enabled = Boolean.parseBoolean(
                        properties.getProperty("enabled", "false"));

                scanRadius = Double.parseDouble(
                        properties.getProperty("scanRadius", "16.0"));

                attackDistance = Double.parseDouble(
                        properties.getProperty("attackDistance", "2.8"));

                attackInterval = Integer.parseInt(
                        properties.getProperty("attackInterval", "12"));

                pauseWhenFull = Boolean.parseBoolean(
                        properties.getProperty("pauseWhenFull", "true"));
            } catch (Exception ignored) {
                // 配置损坏时使用默认值，避免启动失败。
            }

            normalize();
        }

        private static void normalize() {
            if (!Double.isFinite(scanRadius)) scanRadius = 16.0;
            if (!Double.isFinite(attackDistance)) attackDistance = 2.8;

            scanRadius = Mth.clamp(scanRadius, 4.0, 48.0);
            attackDistance = Mth.clamp(attackDistance, 2.0, 5.0);
            attackInterval = Mth.clamp(attackInterval, 1, 40);
        }

        public static void save() {
            normalize();

            Properties properties = new Properties();
            properties.setProperty("enabled", String.valueOf(enabled));
            properties.setProperty("scanRadius", String.valueOf(scanRadius));
            properties.setProperty(
                    "attackDistance", String.valueOf(attackDistance));
            properties.setProperty(
                    "attackInterval", String.valueOf(attackInterval));
            properties.setProperty(
                    "pauseWhenFull", String.valueOf(pauseWhenFull));

            Path path = path();

            try {
                Files.createDirectories(path.getParent());

                try (OutputStream out = Files.newOutputStream(path)) {
                    properties.store(out, "AutoHunt Config");
                }
            } catch (Exception ignored) {
                // 配置保存失败不应导致游戏崩溃。
            }
        }
    }

    public static class ConfigScreen extends Screen {
        public ConfigScreen() {
            super(Component.literal("AutoHunt 设置"));
        }

        @Override
        protected void init() {
            int cx = width / 2;
            int y = height / 4;

            addRenderableWidget(Button.builder(
                    Component.literal("自动刷怪: "
                            + (Config.enabled ? "§a开" : "§c关")),
                    b -> {
                        Config.enabled = !Config.enabled;

                        if (!Config.enabled) {
                            resetState(Minecraft.getInstance());
                        }

                        Config.save();

                        b.setMessage(Component.literal("自动刷怪: "
                                + (Config.enabled ? "§a开" : "§c关")));
                    }).bounds(cx - 110, y, 220, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("扫描半径: "
                            + (int) Config.scanRadius + " 格"),
                    b -> {
                        Config.scanRadius = Config.scanRadius < 32
                                ? Config.scanRadius + 4 : 8;

                        Config.save();

                        b.setMessage(Component.literal("扫描半径: "
                                + (int) Config.scanRadius + " 格"));
                    }).bounds(cx - 110, y + 24, 220, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("攻击距离: "
                            + String.format("%.1f", Config.attackDistance)
                            + " 格"),
                    b -> {
                        Config.attackDistance =
                                Config.attackDistance < 4.0
                                        ? Config.attackDistance + 0.4 : 2.0;

                        Config.save();

                        b.setMessage(Component.literal("攻击距离: "
                                + String.format("%.1f",
                                Config.attackDistance) + " 格"));
                    }).bounds(cx - 110, y + 48, 220, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("攻击间隔: "
                            + Config.attackInterval + " tick"),
                    b -> {
                        Config.attackInterval =
                                Config.attackInterval < 30
                                        ? Config.attackInterval + 2 : 6;

                        Config.save();

                        b.setMessage(Component.literal("攻击间隔: "
                                + Config.attackInterval + " tick"));
                    }).bounds(cx - 110, y + 72, 220, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("满包自动暂停: "
                            + (Config.pauseWhenFull ? "§a开" : "§c关")),
                    b -> {
                        Config.pauseWhenFull = !Config.pauseWhenFull;
                        Config.save();

                        b.setMessage(Component.literal("满包自动暂停: "
                                + (Config.pauseWhenFull ? "§a开" : "§c关")));
                    }).bounds(cx - 110, y + 96, 220, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    b -> onClose()
            ).bounds(cx - 110, y + 132, 220, 20).build());
        }
    }
}
