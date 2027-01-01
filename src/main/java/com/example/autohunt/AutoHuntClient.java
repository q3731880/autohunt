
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
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;

/**
 * AutoHunt v1.2.9
 * Author: q3731880
 *
 * 保留自动寻怪、自动攻击、自动拾取、绕障碍、满包暂停、H 开关、J 设置和配置持久化。
 * 击杀后立刻追踪该击杀点的掉落物；靠近并吸取后马上恢复寻怪，不再原地固定等待。
 */
public class AutoHuntClient implements ClientModInitializer {

    private static final double ATTACK_DISTANCE = 2.8;
    private static final double WEAPON_ATTACK_SPEED = 1.8;
    // 20 ticks / 1.8 攻速约为 11.11 ticks；再由原版攻击蓄力进度作二次保护。
    private static final int ATTACK_INTERVAL_TICKS = (int) Math.round(20.0 / WEAPON_ATTACK_SPEED);
    private static final int KILL_TRACK_TICKS = 80;
    private static final int LOOT_SPOT_TICKS = 300;
    private static final double LOOT_SPOT_RADIUS_SQUARED = 36.0;
    private static final int MAX_ATTACK_RECORDS = 16;
    private static final int MAX_LOOT_SPOTS = 12;
    // 单次击杀拾取优先最多持续 12 秒；无掉落物时只留 5 ticks 观察窗口，避免原地空等。
    private static final int LOOT_PRIORITY_TICKS = 240;
    private static final int LOOT_EMPTY_GRACE_TICKS = 5;
    // 靠近掉落物中心后让原版自动吸取；如果 1 秒仍未吸入，跳过卡住的物品继续处理其他掉落。
    private static final double LOOT_PICKUP_DISTANCE_SQUARED = 0.25;
    private static final int LOOT_NEAR_ITEM_MAX_TICKS = 20;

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

    // 记录辅助曾实际发起攻击的目标，避免仅依赖客户端可能不同步的 lastHurtBy 数据。
    private static final List<AttackRecord> ATTACK_RECORDS = new ArrayList<>();
    // 一段时间内保留多个击杀点，连续杀怪时不会被最新一次击杀覆盖。
    private static final List<KillSpot> LOOT_SPOTS = new ArrayList<>();
    // 当前必须优先处理的击杀点；非空期间暂停切换到其他怪物。
    private static KillSpot priorityLootSpot;
    private static int lootPriorityTicks;
    private static int lootEmptyTicks;
    private static int lootNearItemTicks;

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer("autohunt")
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("1.2.9");
    }

    @Override
    public void onInitializeClient() {
        Config.load();

        InputConstants.Key h = InputConstants.getKey("key.keyboard.h");
        InputConstants.Key j = InputConstants.getKey("key.keyboard.j");

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.toggle", h.getType(), h.getValue(),
                KeyMapping.Category.GAMEPLAY));
        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.settings", j.getType(), j.getValue(),
                KeyMapping.Category.GAMEPLAY));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            resetState(client);
            if (client.player != null) {
                client.player.sendSystemMessage(Component.literal(
                        "§b[AutoHunt] v" + modVersion() + " 加载成功！H 开关 / J 设置"));
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> resetState(client));
        ClientTickEvents.START_CLIENT_TICK.register(AutoHuntClient::onTick);
    }

    private static void resetState(Minecraft client) {
        stopAutoMovement(client);
        clearTargets();
        ATTACK_RECORDS.clear();
        LOOT_SPOTS.clear();
        priorityLootSpot = null;
        lootPriorityTicks = 0;
        lootEmptyTicks = 0;
        lootNearItemTicks = 0;
        pauseTicks = 0;
        pausedByFull = false;
        messageCooldown = 0;
        attackCooldownTicks = 0;
        ignoreMobTicks = 0;
        ignoreItemTicks = 0;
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

        tickLootSpots();
        updateAttackedTargets();

        if (client.gui.screen() == null) {
            while (toggleKey != null && toggleKey.consumeClick()) {
                Config.enabled = !Config.enabled;
                if (!Config.enabled) resetState(client);
                Config.save();
                player.sendSystemMessage(Component.literal(
                        "§b[AutoHunt] " + (Config.enabled ? "§a开启" : "§c关闭")));
            }
            while (settingsKey != null && settingsKey.consumeClick()) {
                client.gui.setScreen(new ConfigScreen());
            }
        }

        if (client.gui.screen() != null || player.isSpectator() || player.isDeadOrDying()) {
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

        // 手动输入优先。疾跑键和攻击键不会再被辅助强制关闭。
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
            player.sendSystemMessage(Component.literal("§a[AutoHunt] 背包有空位，继续。"));
        }

        double radius = Config.scanRadius;
        AABB area = player.getBoundingBox().inflate(radius, 6.0, radius);

        // 处理当前目标状态。击杀点的登记由 updateAttackedTargets() 负责。
        if (currentMob != null && (!currentMob.isAlive() || currentMob.isRemoved())) {
            if (currentMob.getHealth() > 0.0F && currentMob.isRemoved()) {
                removeAttackRecord(currentMob.getId());
            }
            currentMob = null;
            mobTicks = 0;
            mobScanCooldownTicks = 0;
            resetNavigation(client);
        } else if (currentMob != null
                && (currentMob.distanceToSqr(player) > radius * radius * 1.5
                || mobTicks > 100)) {
            removeAttackRecord(currentMob.getId());
            ignoreMobId = currentMob.getId();
            ignoreMobTicks = 25;
            currentMob = null;
            mobTicks = 0;
            mobScanCooldownTicks = 0;
            resetNavigation(client);
        }

        // 击杀后先执行拾取任务：直接追踪该击杀点附近的掉落物。
        // 物品吸取后快速扫描其余掉落；连续 5 ticks 没有材料便恢复寻怪。
        if (priorityLootSpot != null) {
            if (lootPriorityTicks <= 0 || priorityLootSpot.ticksLeft <= 0) {
                finishLootPriority(client);
            } else if (tickLootPriority(client, player, area, radius)) {
                return;
            }
        }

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
            double dy = currentMob.getY() + currentMob.getEyeHeight() * 0.6
                    - (player.getY() + player.getEyeHeight());
            double dz = currentMob.getZ() - player.getZ();
            double distance = Math.sqrt(currentMob.distanceToSqr(player));
            float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);

            faceToward(player, dx, dy, dz);
            if (distance > ATTACK_DISTANCE) {
                setForward(client, true);
                handleObstacle(client, player, false);
            } else {
                stopForward(client);
                clearStrafe(client);
                blockedTicks = 0;
                strafeTicks = 0;
                float remainingYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
                if (Math.abs(remainingYaw) < 15.0F) {
                    attackMob(client, player, currentMob);
                }
            }
            mobTicks++;
            return;
        }

        stopAutoMovement(client);

        if (currentItem != null && (!currentItem.isAlive()
                || currentItem.getItem().isEmpty()
                || itemTicks > 160
                || !isEligibleDrop(currentItem))) {
            if (currentItem.isAlive()) {
                ignoreItemId = currentItem.getId();
                ignoreItemTicks = 20;
            }
            currentItem = null;
            itemTicks = 0;
            itemScanCooldownTicks = 0;
            resetNavigation(client);
        }

        if (currentItem == null && itemScanCooldownTicks == 0) {
            currentItem = pickEligibleItem(client, player, area, radius);
            itemScanCooldownTicks = currentItem == null ? 2 : 1;
            if (currentItem != null) {
                itemTicks = 0;
                resetNavigation(client);
            }
        }

        if (currentItem != null) {
            double distance = Math.sqrt(currentItem.distanceToSqr(player));
            if (distance <= 1.0) {
                stopAutoMovement(client);
                itemTicks++;
                return;
            }
            faceToward(player, currentItem.getX() - player.getX(), 0,
                    currentItem.getZ() - player.getZ());
            setForward(client, true);
            handleObstacle(client, player, true);
            itemTicks++;
        }
    }

    private static void tickLootSpots() {
        Iterator<KillSpot> iterator = LOOT_SPOTS.iterator();
        while (iterator.hasNext()) {
            KillSpot spot = iterator.next();
            spot.ticksLeft--;
            if (spot.ticksLeft <= 0) iterator.remove();
        }
    }

    private static void updateAttackedTargets() {
        Iterator<AttackRecord> iterator = ATTACK_RECORDS.iterator();
        while (iterator.hasNext()) {
            AttackRecord record = iterator.next();
            LivingEntity target = record.target;
            record.ticksLeft--;

            if (target.getHealth() <= 0.0F || target.isDeadOrDying()) {
                // 记录仍在追踪名单里的真实死亡，不在 ticksLeft 刚好归零时漏记。
                activateLootPriority(rememberKillLocation(target));
                iterator.remove();
            } else if (target.isRemoved()) {
                // 服务器可能先移除实体、稍后/不同步更新客户端生命值。
                // 对辅助近期实际攻击过且仍在追踪窗口中的目标，按疑似击杀处理，
                // 避免在“实体已移除但血量仍大于 0”时直接丢弃击杀点。
                activateLootPriority(rememberKillLocation(target));
                iterator.remove();
            } else if (record.ticksLeft <= 0) {
                iterator.remove();
            }
        }
    }

    private static KillSpot rememberKillLocation(LivingEntity target) {
        if (target == null) return null;
        double x = target.getX();
        double y = target.getY();
        double z = target.getZ();

        // 同一区域连续击杀时延长窗口，不反复创建重叠位置。
        for (KillSpot spot : LOOT_SPOTS) {
            double dx = spot.x - x;
            double dy = spot.y - y;
            double dz = spot.z - z;
            if (dx * dx + dy * dy + dz * dz <= 4.0) {
                spot.ticksLeft = LOOT_SPOT_TICKS;
                return spot;
            }
        }
        if (LOOT_SPOTS.size() >= MAX_LOOT_SPOTS) {
            KillSpot removed = LOOT_SPOTS.remove(0);
            if (priorityLootSpot == removed) priorityLootSpot = null;
        }
        KillSpot spot = new KillSpot(x, y, z, LOOT_SPOT_TICKS);
        LOOT_SPOTS.add(spot);
        return spot;
    }

    private static void activateLootPriority(KillSpot spot) {
        if (spot == null) return;
        priorityLootSpot = spot;
        lootPriorityTicks = LOOT_PRIORITY_TICKS;
        lootEmptyTicks = 0;
        lootNearItemTicks = 0;

        // 击杀成立后立刻抢占寻怪状态，先拿刚掉落的材料，不再继续追下一只怪。
        currentMob = null;
        mobTicks = 0;
        mobScanCooldownTicks = 0;
        currentItem = null;
        itemTicks = 0;
        itemScanCooldownTicks = 0;
        resetNavigation(Minecraft.getInstance());
    }

    /**
     * @return true 表示本 tick 由拾取优先流程处理；false 表示可以立刻恢复寻怪。
     */
    private static boolean tickLootPriority(
            Minecraft client, LocalPlayer player, AABB area, double radius) {
        if (priorityLootSpot == null) return false;

        lootPriorityTicks--;
        if (lootPriorityTicks <= 0 || priorityLootSpot.ticksLeft <= 0) {
            finishLootPriority(client);
            return false;
        }

        // 拾取期间不允许原目标或其他怪物抢回控制权。
        currentMob = null;
        mobTicks = 0;

        if (currentItem != null && (!currentItem.isAlive()
                || currentItem.getItem().isEmpty()
                || !isEligibleDrop(currentItem, priorityLootSpot))) {
            currentItem = null;
            itemTicks = 0;
            lootNearItemTicks = 0;
            itemScanCooldownTicks = 0;
            lootEmptyTicks = 0;
            resetNavigation(client);
        }

        // 击杀点周围每 tick 扫描：物品一旦出现就立即追，不再等待固定 1.2 秒。
        if (currentItem == null) {
            currentItem = pickEligibleItem(
                    client, player, area, radius, priorityLootSpot);
            if (currentItem != null) {
                itemTicks = 0;
                lootNearItemTicks = 0;
                lootEmptyTicks = 0;
                resetNavigation(client);
            }
        }

        if (currentItem != null) {
            double distanceSquared = currentItem.distanceToSqr(player);
            if (distanceSquared <= LOOT_PICKUP_DISTANCE_SQUARED) {
                // 进入贴近距离后让游戏原版自动吸取；不再盲目继续移动冲过物品。
                stopAutoMovement(client);
                clearStrafe(client);
                lootNearItemTicks++;
                itemTicks++;

                // 正常掉落物会自动进入背包。如果物品一直无法吸取（例如被阻挡），
                // 不让它无限卡住刷怪流程；短暂跳过后仍可能拾取其他材料。
                if (lootNearItemTicks >= LOOT_NEAR_ITEM_MAX_TICKS) {
                    ignoreItemId = currentItem.getId();
                    ignoreItemTicks = 100;
                    currentItem = null;
                    itemTicks = 0;
                    lootNearItemTicks = 0;
                    itemScanCooldownTicks = 0;
                    resetNavigation(client);
                }
                return true;
            }

            lootNearItemTicks = 0;
            faceToward(player,
                    currentItem.getX() - player.getX(),
                    currentItem.getY() - player.getY(),
                    currentItem.getZ() - player.getZ());
            setForward(client, true);
            handleObstacle(client, player, true);
            itemTicks++;
            return true;
        }

        // 该击杀点连续 5 ticks 都没有发现未拾取物品，立刻切回寻找下一只怪。
        // 不再先跑回原地站 1.2 秒；如果物品刚好晚一瞬间生成，这 0.25 秒窗口仍会接住。
        stopAutoMovement(client);
        clearStrafe(client);
        lootNearItemTicks = 0;
        lootEmptyTicks++;
        if (lootEmptyTicks >= LOOT_EMPTY_GRACE_TICKS) {
            finishLootPriority(client);
            return false;
        }
        return true;
    }

    private static void finishLootPriority(Minecraft client) {
        priorityLootSpot = null;
        lootPriorityTicks = 0;
        lootEmptyTicks = 0;
        lootNearItemTicks = 0;
        currentItem = null;
        itemTicks = 0;
        itemScanCooldownTicks = 0;
        resetNavigation(client);
        stopAutoMovement(client);
    }

    private static boolean isEligibleDrop(ItemEntity item) {
        if (item == null || !item.isAlive() || item.getItem().isEmpty() || LOOT_SPOTS.isEmpty()) {
            return false;
        }
        for (KillSpot spot : LOOT_SPOTS) {
            if (isEligibleDrop(item, spot)) return true;
        }
        return false;
    }

    private static boolean isEligibleDrop(ItemEntity item, KillSpot spot) {
        if (item == null || !item.isAlive() || item.getItem().isEmpty() || spot == null) {
            return false;
        }
        double dx = item.getX() - spot.x;
        double dy = item.getY() - spot.y;
        double dz = item.getZ() - spot.z;
        return dx * dx + dy * dy + dz * dz <= LOOT_SPOT_RADIUS_SQUARED;
    }

    private static ItemEntity pickEligibleItem(
            Minecraft client, LocalPlayer player, AABB area, double radius) {
        return pickEligibleItem(client, player, area, radius, null);
    }

    private static ItemEntity pickEligibleItem(
            Minecraft client, LocalPlayer player, AABB area, double radius, KillSpot focusSpot) {
        if (client.level == null || (focusSpot == null && LOOT_SPOTS.isEmpty())) return null;

        // 有明确击杀点时，以击杀点为中心搜物品，不再受玩家当前高度 +/-6 格限制。
        // 这样能找到台阶、斜坡或高低差位置上已经生成的掉落物。
        AABB searchArea = area;
        if (focusSpot != null) {
            double range = Math.sqrt(LOOT_SPOT_RADIUS_SQUARED);
            searchArea = new AABB(
                    focusSpot.x - range, focusSpot.y - range, focusSpot.z - range,
                    focusSpot.x + range, focusSpot.y + range, focusSpot.z + range);
        }

        List<ItemEntity> items = client.level.getEntitiesOfClass(
                ItemEntity.class, searchArea,
                item -> item.isAlive()
                        && !item.getItem().isEmpty()
                        && !(ignoreItemTicks > 0 && item.getId() == ignoreItemId)
                        && (focusSpot == null
                        ? item.distanceToSqr(player) <= radius * radius && isEligibleDrop(item)
                        : isEligibleDrop(item, focusSpot)));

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
            Minecraft client, LocalPlayer player, AABB area, double radius) {
        if (client.level == null) return null;
        List<Monster> mobs = client.level.getEntitiesOfClass(
                Monster.class, area,
                mob -> mob.isAlive()
                        && !mob.isSpectator()
                        && !(ignoreMobTicks > 0 && mob.getId() == ignoreMobId)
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

    private static void recordAttack(LivingEntity target) {
        if (target == null) return;
        for (AttackRecord record : ATTACK_RECORDS) {
            if (record.target.getId() == target.getId()) {
                record.ticksLeft = KILL_TRACK_TICKS;
                return;
            }
        }
        if (ATTACK_RECORDS.size() >= MAX_ATTACK_RECORDS) ATTACK_RECORDS.remove(0);
        ATTACK_RECORDS.add(new AttackRecord(target, KILL_TRACK_TICKS));
    }

    private static void removeAttackRecord(int entityId) {
        ATTACK_RECORDS.removeIf(record -> record.target.getId() == entityId);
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

        int x = Mth.floor(player.getX() + fx * 0.85 + rx * side * 0.55);
        int z = Mth.floor(player.getZ() + fz * 0.85 + rz * side * 0.55);
        int y = Mth.floor(player.getY());
        BlockPos feet = new BlockPos(x, y, z);
        return !hasCollision(player, feet)
                && !hasCollision(player, feet.above())
                && hasCollision(player, feet.below());
    }

    private static void handleObstacle(
            Minecraft client, LocalPlayer player, boolean forItem) {
        boolean forwardSafe = safeAhead(player, 0);
        boolean colliding = player.horizontalCollision && player.onGround();

        if (!forwardSafe) {
            stopForward(client);
            blockedTicks++;
            boolean leftSafe = safeAhead(player, -1);
            boolean rightSafe = safeAhead(player, 1);
            if (strafeTicks <= 0) {
                if (leftSafe || rightSafe) {
                    strafeDir = leftSafe && rightSafe ? -strafeDir : (rightSafe ? 1 : -1);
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
                    strafeDir = leftSafe && rightSafe ? -strafeDir : (rightSafe ? 1 : -1);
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
                ignoreItemTicks = 20;
                currentItem = null;
                itemTicks = 0;
                itemScanCooldownTicks = 0;
            } else if (currentMob != null) {
                ignoreMobId = currentMob.getId();
                ignoreMobTicks = 20;
                removeAttackRecord(currentMob.getId());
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
            Minecraft client, LocalPlayer player, LivingEntity target) {
        if (target == null || !target.isAlive() || client.gameMode == null) return;
        if (attackCooldownTicks > 0) return;
        // 使用原版攻速蓄力，确保没有蓄满时不挥击；固定 11 ticks 对应 1.8 攻速。
        if (player.getAttackStrengthScale(0.5F) < 0.99F) return;

        client.gameMode.attack(player, target);
        player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        recordAttack(target);
        attackCooldownTicks = ATTACK_INTERVAL_TICKS;
    }

    private static void faceToward(
            LocalPlayer player, double dx, double dy, double dz) {
        double horizontalSq = dx * dx + dz * dz;
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float deltaYaw = Mth.wrapDegrees(yaw - player.getYRot());
        player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -24.0F, 24.0F));

        if (horizontalSq > 0.01) {
            float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(horizontalSq)));
            float deltaPitch = Mth.wrapDegrees(pitch - player.getXRot());
            player.setXRot(player.getXRot() + Mth.clamp(deltaPitch, -12.0F, 12.0F));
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
        // 不再修改 keySprint：正常疾跑由玩家自己控制。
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
            if (stack.isEmpty() || stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    private static final class AttackRecord {
        private final LivingEntity target;
        private int ticksLeft;

        private AttackRecord(LivingEntity target, int ticksLeft) {
            this.target = target;
            this.ticksLeft = ticksLeft;
        }
    }

    private static final class KillSpot {
        private final double x;
        private final double y;
        private final double z;
        private int ticksLeft;

        private KillSpot(double x, double y, double z, int ticksLeft) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.ticksLeft = ticksLeft;
        }
    }

    public static class Config {
        public static boolean enabled = false;
        public static double scanRadius = 18.0;
        // 保留原功能但不再放进设置界面。
        public static boolean pauseWhenFull = true;

        private static Path path() {
            return FabricLoader.getInstance().getConfigDir().resolve("autohunt.properties");
        }

        public static void load() {
            Path path = path();
            if (!Files.exists(path)) return;

            Properties properties = new Properties();
            try (InputStream in = Files.newInputStream(path)) {
                properties.load(in);
                enabled = Boolean.parseBoolean(properties.getProperty("enabled", "false"));
                scanRadius = Double.parseDouble(properties.getProperty("scanRadius", "18.0"));
                pauseWhenFull = Boolean.parseBoolean(properties.getProperty("pauseWhenFull", "true"));
            } catch (Exception ignored) {
                // 配置内容损坏时使用默认值，不让配置文件导致游戏启动失败。
            }
            normalize();
        }

        private static void normalize() {
            if (!Double.isFinite(scanRadius)) scanRadius = 18.0;
            scanRadius = Mth.clamp(scanRadius, 15.0, 20.0);
        }

        public static void save() {
            normalize();
            Properties properties = new Properties();
            properties.setProperty("enabled", String.valueOf(enabled));
            properties.setProperty("scanRadius", String.valueOf(scanRadius));
            properties.setProperty("pauseWhenFull", String.valueOf(pauseWhenFull));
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
                    Component.literal("自动刷怪: " + (Config.enabled ? "§a开" : "§c关")),
                    button -> {
                        Config.enabled = !Config.enabled;
                        if (!Config.enabled) resetState(Minecraft.getInstance());
                        Config.save();
                        button.setMessage(Component.literal(
                                "自动刷怪: " + (Config.enabled ? "§a开" : "§c关")));
                    }).bounds(cx - 110, y, 220, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("扫描半径: " + (int) Config.scanRadius + " 格（点击切换）"),
                    button -> {
                        if (Config.scanRadius < 16.0) {
                            Config.scanRadius = 18.0;
                        } else if (Config.scanRadius < 19.0) {
                            Config.scanRadius = 20.0;
                        } else {
                            Config.scanRadius = 15.0;
                        }
                        Config.save();
                        button.setMessage(Component.literal(
                                "扫描半径: " + (int) Config.scanRadius + " 格（点击切换）"));
                    }).bounds(cx - 110, y + 28, 220, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    button -> Minecraft.getInstance().gui.setScreen(null))
                    .bounds(cx - 110, y + 64, 220, 20).build());
        }
    }
}
