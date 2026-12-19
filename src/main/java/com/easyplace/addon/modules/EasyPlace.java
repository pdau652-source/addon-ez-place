package com.easyplace.addon.modules;

import com.easyplace.addon.EasyPlaceAddon;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.BlockState;
import net.minecraft.block.FluidBlock;
import net.minecraft.block.ShapeContext;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.state.property.Property;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.lang.reflect.Method;
import java.util.*;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Easy Place + Aura build theo schematic Litematica.
 * Không dùng Baritone: module tự tìm mặt đặt + góc nhìn sao cho block ra đúng hướng/đúng state.
 */
public class EasyPlace extends Module {
    public enum Mode {
        Easy,   // chỉ đặt tại ô đang nhìn, tự đúng hướng
        Aura    // tự đặt xung quanh, auto build
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Mode> mode = sgGeneral.add(new EnumSetting.Builder<Mode>()
        .name("mode")
        .description("Easy: đặt ô đang nhìn. Aura: tự đặt mọi block schematic xung quanh.")
        .defaultValue(Mode.Aura)
        .build());

    private final Setting<Double> range = sgGeneral.add(new DoubleSetting.Builder()
        .name("range")
        .description("Tầm đặt block.")
        .defaultValue(4.5)
        .min(1)
        .sliderMax(6)
        .build());

    private final Setting<Integer> blocksPerTick = sgGeneral.add(new IntSetting.Builder()
        .name("blocks-per-tick")
        .description("Số block đặt tối đa mỗi tick (Aura).")
        .defaultValue(25)
        .min(1)
        .sliderMax(100)
        .build());

    private final Setting<Integer> delay = sgGeneral.add(new IntSetting.Builder()
        .name("delay")
        .description("Delay giữa các lượt đặt (tick). 0 = không delay.")
        .defaultValue(0)
        .min(0)
        .sliderMax(20)
        .build());

    private final Setting<Boolean> legit = sgGeneral.add(new BoolSetting.Builder()
        .name("legit")
        .description("Giảm tốc độ cho giống người chơi thật (1 block/lượt, delay >= 2 tick, tầm <= 4). Bật khi chơi server có anticheat.")
        .defaultValue(false)
        .build());

    private final Setting<Boolean> swing =sgGeneral.add(new BoolSetting.Builder()
        .name("swing")
        .description("Vung tay khi đặt.")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> autoSwitch = sgGeneral.add(new BoolSetting.Builder()
        .name("auto-switch")
        .description("Tự chuyển sang block cần đặt trong hotbar.")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> bottomUp = sgGeneral.add(new BoolSetting.Builder()
        .name("bottom-up")
        .description("Build từ dưới lên để block luôn có chỗ tựa.")
        .defaultValue(true)
        .build());

    // Các góc nhìn thử để ra đúng hướng: 4 hướng chính trước, rồi các bước 22.5 độ (biển, banner...)
    private static final List<float[]> ROTATIONS = new ArrayList<>();
    static {
        float[] pitches = {0f, 90f, -90f};
        float[] cardinal = {0f, 90f, 180f, -90f};
        for (float p : pitches) for (float y : cardinal) ROTATIONS.add(new float[]{y, p});
        for (int i = 0; i < 16; i++) {
            float y = i * 22.5f;
            if (y % 90f == 0f) continue;
            ROTATIONS.add(new float[]{y, 0f});
        }
    }

    // Property tự tính khi đặt, bỏ qua khi so sánh state
    private static final Set<String> IGNORED = Set.of(
        "waterlogged", "powered", "lit", "persistent", "distance", "triggered", "snowy",
        "north", "south", "east", "west", "up", "down", "shape", "age", "stage", "moisture",
        "power", "level", "bites", "occupied", "open"
    );

    private final Map<BlockPos, Integer> failed = new HashMap<>();
    private int timer;

    private static Method getSchematicWorld;
    private static boolean reflectionTried;

    public EasyPlace() {
        super(EasyPlaceAddon.CATEGORY, "easy-place", "Tự đặt block đúng hướng theo schematic (Litematica), có Aura auto build.");
    }

    @Override
    public void onDeactivate() {
        failed.clear();
        timer = 0;
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null || mc.interactionManager == null || mc.getNetworkHandler() == null) return;

        if (timer > 0) {
            timer--;
            return;
        }

        World schematic = getSchematic();
        if (schematic == null) return;

        // dọn cache lỗi cũ
        int age = mc.player.age;
        failed.values().removeIf(until -> until <= age);

        List<BlockPos> targets = new ArrayList<>();
        if (mode.get() == Mode.Easy) {
            if (mc.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
                BlockPos clicked = hit.getBlockPos();
                BlockPos pos = mc.world.getBlockState(clicked).isReplaceable() ? clicked : clicked.offset(hit.getSide());
                targets.add(pos);
            }
        } else {
            collectAround(schematic, targets);
        }
        if (targets.isEmpty()) return;

        timer = legit.get() ? Math.max(2, delay.get()) : delay.get();

        int max = (mode.get() == Mode.Easy || legit.get()) ? 1 : blocksPerTick.get();
        int placed = 0;

        float origYaw = mc.player.getYaw();
        float origPitch = mc.player.getPitch();
        boolean sneakSent = false;
        int prevSlot = mc.player.getInventory().getSelectedSlot();
        boolean swapped = false;

        for (BlockPos pos : targets) {
            if (placed >= max) break;
            if (failed.containsKey(pos)) continue;

            BlockState want = schematic.getBlockState(pos);
            if (want.isAir() || want.getBlock() instanceof FluidBlock) continue;
            if (!mc.world.getBlockState(pos).isReplaceable()) continue;
            if (!mc.world.canPlace(want, pos, ShapeContext.of(mc.player))) continue;

            Item item = want.getBlock().asItem();
            if (item == Items.AIR) continue;

            FindItemResult slot = InvUtils.findInHotbar(item);
            if (!slot.found()) continue;

            Placement p = findPlacement(pos, want);
            if (p == null) {
                failed.put(pos.toImmutable(), age + 20);
                continue;
            }

            if (autoSwitch.get() && slot.slot() != mc.player.getInventory().getSelectedSlot()) {
                InvUtils.swap(slot.slot(), false);
                swapped = true;
            } else if (!autoSwitch.get() && !mc.player.getMainHandStack().isOf(item)) {
                continue;
            }

            if (!sneakSent && !mc.player.isSneaking()) {
                mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.PRESS_SHIFT_KEY));
                sneakSent = true;
            }

            // gửi góc nhìn rồi đặt ngay trong cùng tick
            mc.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(p.yaw, p.pitch, mc.player.isOnGround(), mc.player.horizontalCollision));
            mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, new BlockHitResult(p.hit, p.face, p.neighbor, false));
            if (swing.get()) mc.player.swingHand(Hand.MAIN_HAND);
            placed++;
        }

        if (placed > 0) {
            // trả lại góc nhìn thật
            mc.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(origYaw, origPitch, mc.player.isOnGround(), mc.player.horizontalCollision));
        }
        if (sneakSent) {
            mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.RELEASE_SHIFT_KEY));
        }
        if (swapped) {
            InvUtils.swap(prevSlot, false);
        }
    }

    private double effectiveRange() {
        return legit.get() ? Math.min(range.get(), 4.0) : range.get();
    }

    private void collectAround(World schematic, List<BlockPos> out) {
        double r = effectiveRange();
        int ri = (int) Math.ceil(r);
        BlockPos base = mc.player.getBlockPos();
        Vec3d eye = mc.player.getEyePos();
        BlockPos.Mutable m = new BlockPos.Mutable();

        for (int x = -ri; x <= ri; x++) {
            for (int y = -ri; y <= ri; y++) {
                for (int z = -ri; z <= ri; z++) {
                    m.set(base.getX() + x, base.getY() + y, base.getZ() + z);
                    if (eye.squaredDistanceTo(Vec3d.ofCenter(m)) > r * r) continue;
                    BlockState want = schematic.getBlockState(m);
                    if (want.isAir()) continue;
                    if (!mc.world.getBlockState(m).isReplaceable()) continue;
                    out.add(m.toImmutable());
                }
            }
        }

        final boolean up = bottomUp.get();
        out.sort((a, b) -> {
            if (up && a.getY() != b.getY()) return Integer.compare(a.getY(), b.getY());
            return Double.compare(eye.squaredDistanceTo(Vec3d.ofCenter(a)), eye.squaredDistanceTo(Vec3d.ofCenter(b)));
        });
    }

    private record Placement(BlockPos neighbor, Direction face, Vec3d hit, float yaw, float pitch) {}

    /**
     * Mô phỏng việc đặt block: thử từng mặt kề, từng vị trí click, từng góc nhìn
     * cho tới khi getPlacementState ra đúng state của schematic.
     */
    private Placement findPlacement(BlockPos pos, BlockState want) {
        Vec3d eye = mc.player.getEyePos();
        double r2 = effectiveRange() * effectiveRange();
        float origYaw = mc.player.getYaw();
        float origPitch = mc.player.getPitch();
        ItemStack stack = new ItemStack(want.getBlock().asItem());

        try {
            for (Direction dir : Direction.values()) {
                BlockPos n = pos.offset(dir);
                if (mc.world.getBlockState(n).isReplaceable()) continue; // cần block tựa

                Direction face = dir.getOpposite();
                double[] offsets = face.getAxis().isHorizontal() ? new double[]{0.25, -0.25} : new double[]{0};

                for (double off : offsets) {
                    Vec3d hit = Vec3d.ofCenter(n)
                        .add(face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5)
                        .add(0, off, 0);
                    if (eye.squaredDistanceTo(hit) > r2) continue;

                    BlockHitResult bhr = new BlockHitResult(hit, face, n, false);

                    for (float[] rot : ROTATIONS) {
                        mc.player.setYaw(rot[0]);
                        mc.player.setPitch(rot[1]);

                        ItemPlacementContext ctx = new ItemPlacementContext(mc.player, Hand.MAIN_HAND, stack, bhr);
                        if (!ctx.getBlockPos().equals(pos)) break; // vị trí đặt không phụ thuộc góc nhìn
                        if (!ctx.canPlace()) break;

                        BlockState got = want.getBlock().getPlacementState(ctx);
                        if (got != null && matches(got, want) && got.canPlaceAt(mc.world, pos)) {
                            return new Placement(n, face, hit, rot[0], rot[1]);
                        }
                    }
                }
            }
        } finally {
            mc.player.setYaw(origYaw);
            mc.player.setPitch(origPitch);
        }
        return null;
    }

    private static boolean matches(BlockState got, BlockState want) {
        if (got.getBlock() != want.getBlock()) return false;
        for (Property<?> prop : want.getProperties()) {
            if (IGNORED.contains(prop.getName())) continue;
            if (!got.contains(prop)) return false;
            if (!got.get(prop).equals(want.get(prop))) return false;
        }
        return true;
    }

    /** Lấy world schematic của Litematica bằng reflection (không cần dependency lúc build). */
    private static World getSchematic() {
        if (!reflectionTried) {
            reflectionTried = true;
            try {
                Class<?> c = Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler");
                getSchematicWorld = c.getMethod("getSchematicWorld");
            } catch (Throwable ignored) {
                getSchematicWorld = null;
            }
        }
        if (getSchematicWorld == null) return null;
        try {
            Object w = getSchematicWorld.invoke(null);
            return w instanceof World world ? world : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
