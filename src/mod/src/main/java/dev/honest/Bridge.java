package dev.honest;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * Bridging: a 1-wide road of blocks laid out from under my feet along a compass direction, flat or climbing.
 *
 * What a vanilla server allows a client: a block goes against a face of a solid block that the crosshair is on, within
 * reach (the server checks only the distance and that the clicked point is on the clicked block — no rate limit, no
 * check of where I look). The client picks the crosshair target once per tick, so ONE block per tick is the ceiling
 * without faked packets; the real limit is how fast I move. Ways of moving, fastest first:
 *
 *  - fast (cheat mode, flat): sprint-jump forward; in the air, on the ticks a block is due, snap round, put it against
 *    the front face of the last one, snap back (a "telly bridge" with perfect hands). ~7 m/s, about sprint-jump speed.
 *  - walk: walk backwards facing the bridge, click the tick my eyes pass the edge (no sneaking needed). ~4.3 m/s.
 *  - safe: the same, sneaking the whole way: can't walk off an edge. ~1.3 m/s.
 *
 * Climbing ("up", rise 1 every `run` columns): two blocks diagonally apart touch only along an edge, so a staircase
 * can't be built face to face — each step needs a block under it (2 blocks a step at 45°). Jump, put the step under
 * my feet once they're above it, and while coming down put the next step's under-block against its front face.
 *
 * Honest mode can use walk/safe and climbing: the hand is the human aim model, clicks are capped at 12/s, and a support
 * must be a block I've seen. Its walk is a ninja bridge (a fixed downward look, clicked as the edge comes into the
 * crosshair, a tap of sneak when the timing is off). The telly needs a 180° flick twice per jump: not for that hand.
 */
public final class Bridge implements Controller.Task {
    enum Kind { FLAT, FILLER, TOP }
    record Cell(BlockPos pos, int col, Kind kind) {}
    record Aim(float yaw, float pitch, BlockPos support, Direction face) {}

    final Direction dir; final int length, run; final List<String> blocks; final String mode;
    final boolean cheat = Cheat.ON;
    BlockPos origin; Vec3 o0; int dx, dz, lx, lz; float yawFwd, yawBack;
    final List<Cell> plan = new ArrayList<>(); final List<String> notes = new ArrayList<>();
    int[] surface; boolean[] tall;   // per column: the y I stand at on it; 3 blocks of air above (room to jump)
    int next = 0, t = 0, lastProgress = 0, placed = 0, misses = 0;
    double a0; Map<String, Integer> have0;
    String why = "";
    public boolean debug = false;   // a line per tick into the client log (latest.log): what I saw, did and why
    void trace(LocalPlayer pl, String what) {
        if (debug) HonestClient.LOG.info(String.format(Locale.ROOT, "[bridge] t%d a=%.3f v=%.3f y=%.3f vy=%.3f g=%b yaw=%.1f p=%.1f next=%d %s",
                t, along(pl.position()), pl.getDeltaMovement().x * dx + pl.getDeltaMovement().z * dz, pl.getY(), pl.getDeltaMovement().y,
                pl.onGround(), pl.getYRot(), pl.getXRot(), next, what));
    }

    public Bridge(Direction dir, int length, List<String> blocks, int run, String mode) {
        this.dir = dir; this.length = Math.max(1, Math.min(length, 512)); this.blocks = blocks; this.run = Math.max(0, run); this.mode = mode;
    }

    public String describe() {
        return "bridge " + dir.getName() + " " + length + (run > 0 ? " up 1/" + run : "") + " with " + String.join(",", blocks) + " (" + mode + ")"
                + (plan.isEmpty() ? "" : ", " + Math.min(next, plan.size()) + "/" + plan.size() + " placed");
    }
    public boolean ownsInput() { return true; }
    public void cancel(Minecraft mc) { keys(mc, false, false, false, false, false, false, false); }

    // ------------------------------------------------------------------ geometry
    double along(Vec3 p) { return (p.x - o0.x) * dx + (p.z - o0.z) * dz + 0.5; }   // origin column spans [0,1)
    double lateral(Vec3 p) { return (p.x - o0.x) * lx + (p.z - o0.z) * lz; }
    static float yawOf(double x, double z) { return (float) Math.toDegrees(Math.atan2(-x, z)); }

    /** what I know is there: the chunk's truth in cheat mode, my memory of what I've seen otherwise (null = never seen) */
    BlockState known(Minecraft mc, BlockPos p) {
        return cheat ? mc.level.getBlockState(p) : Perception.MAP.get(p.getX(), p.getY(), p.getZ());
    }
    static boolean filled(Minecraft mc, BlockPos p) {
        BlockState s = mc.level.getBlockState(p);
        return !s.canBeReplaced() && !s.getCollisionShape(mc.level, p).isEmpty();
    }
    /** a cell of the road that's already solid, as far as I can know: in normal mode only if I put it there myself
     *  (I watched it appear under the crosshair) or I've seen it */
    final Set<BlockPos> clickedInto = new HashSet<>();
    boolean done(Minecraft mc, BlockPos p) {
        if (!filled(mc, p)) return false;
        if (cheat || clickedInto.contains(p)) return true;
        BlockState s = known(mc, p); return s != null && !s.canBeReplaced();
    }
    boolean passable(Minecraft mc, BlockPos p) {
        BlockState s = known(mc, p);
        return s == null || s.getCollisionShape(mc.level, p).isEmpty() && !s.getFluidState().is(net.minecraft.tags.FluidTags.LAVA);
    }
    /** a block I can put another against with a right-click (not one that opens, toggles or swallows the block) */
    boolean support(Minecraft mc, BlockPos p) {
        BlockState s = known(mc, p);
        if (s == null || s.isAir() || !s.getFluidState().isEmpty() || s.canBeReplaced()) return false;
        Block b = s.getBlock();
        if (b instanceof DoorBlock || b instanceof TrapDoorBlock || b instanceof FenceGateBlock || b instanceof ButtonBlock
                || b instanceof LeverBlock || b instanceof BedBlock) return false;
        return s.getMenuProvider(mc.level, p) == null;
    }

    // ------------------------------------------------------------------ setup
    String start(Minecraft mc, LocalPlayer pl) {
        if (!pl.onGround()) return "stand on something first (I'm not on the ground)";
        if (pl.isPassenger() || pl.getAbilities().flying) return "get off / stop flying first";
        if (!cheat && mode.equals("fast")) return "refused: the fast (telly) bridge needs a 180° turn twice in every jump — "
                + "faster than this hand turns. Normal mode has walk (a ninja bridge) and safe";
        for (String b : blocks) {
            var item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.withDefaultNamespace(b));
            if (item.isEmpty() || !(item.get() instanceof BlockItem bi)) return "'" + b + "' isn't a block I can place";
            BlockState d = bi.getBlock().defaultBlockState();
            if (bi.getBlock() instanceof FallingBlock) return b + " falls when nothing holds it up — pick a block that stays put";
            if (!d.isCollisionShapeFullBlock(mc.level, BlockPos.ZERO)) return b + " isn't a full block (can't stand on its edge, can't build against it)";
        }
        if (pl.isUsingItem()) pl.releaseUsingItem();
        Controller.letGoOfAttack(mc);
        origin = pl.getOnPos();
        if (!filled(mc, origin)) return "can't tell what I stand on (" + origin.toShortString() + ")";
        o0 = Vec3.atBottomCenterOf(origin);
        dx = dir.getStepX(); dz = dir.getStepZ(); Direction cw = dir.getClockWise(); lx = cw.getStepX(); lz = cw.getStepZ();
        yawFwd = yawOf(dx, dz); yawBack = Mth.wrapDegrees(yawFwd + 180f);
        have0 = counts(pl);
        int avail = 0; for (String b : blocks) avail += have0.getOrDefault(b, 0);
        if (avail == 0) return "I have no " + String.join(" or ", blocks);
        // the plan: column by column, stopping short of anything in the way or of running out of blocks
        surface = new int[length + 1]; tall = new boolean[length + 1];
        surface[0] = origin.getY() + 1; tall[0] = passable(mc, origin.above(3));
        int y0 = origin.getY(), level = y0, need = 0;
        for (int i = 1; i <= length; i++) {
            int L = run == 0 ? y0 : y0 + i / run;
            BlockPos col = origin.relative(dir, i);
            List<Cell> add = new ArrayList<>();
            if (L > level) { add.add(new Cell(col.atY(level), i, Kind.FILLER)); add.add(new Cell(col.atY(L), i, Kind.TOP)); }
            else add.add(new Cell(col.atY(L), i, Kind.FLAT));
            String stop = null;
            for (Cell c : add) {
                BlockState s = known(mc, c.pos);
                if (s != null && !s.canBeReplaced() && s.getCollisionShape(mc.level, c.pos).isEmpty()) stop = Perception.blockName(s) + " at " + c.pos.toShortString() + " is in the way";
            }
            BlockPos top = col.atY(L);
            for (int h = 1; h <= (L > level ? 3 : 2) && stop == null; h++)
                if (!passable(mc, top.above(h))) stop = "no headroom: " + Perception.blockName(known(mc, top.above(h))) + " at " + top.above(h).toShortString();
            if (L > level && stop == null && !passable(mc, origin.relative(dir, i - 1).atY(level).above(3)))   // (the jump up starts there)
                stop = "no room to jump: " + origin.relative(dir, i - 1).atY(level).above(3).toShortString() + " is solid";
            int cost = 0; for (Cell c : add) if (!done(mc, c.pos)) cost++;
            if (stop == null && need + cost > avail) stop = "enough blocks for " + (i - 1) + " of " + length + " (have " + avail + ")";
            if (stop != null) { notes.add("stops after " + (i - 1) + ": " + stop); break; }
            need += cost; plan.addAll(add); level = L;
            surface[i] = L + 1; tall[i] = passable(mc, top.above(3));
        }
        if (plan.isEmpty()) return "can't bridge " + dir.getName() + ": " + notes.get(0);
        a0 = along(pl.position());
        return null;
    }

    static Map<String, Integer> counts(LocalPlayer pl) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < 36; i++) { ItemStack s = pl.getInventory().getItem(i); if (!s.isEmpty()) m.merge(Perception.itemName(s), s.getCount(), Integer::sum); }
        return m;
    }

    /** the best of my blocks in hand (the first in the list that I still have): false = none left */
    boolean ensureBlock(Minecraft mc, LocalPlayer pl) {
        var inv = pl.getInventory();
        for (String b : blocks) {
            if (Perception.itemName(pl.getMainHandItem()).equals(b)) return true;
            for (int i = 0; i < 9; i++) if (Perception.itemName(inv.getItem(i)).equals(b)) { Controller.press(mc.options.keyHotbarSlots[i]); return true; }
            for (int i = 9; i < 36; i++) if (Perception.itemName(inv.getItem(i)).equals(b)) {
                if (pl.containerMenu != pl.inventoryMenu) return false;
                int h = -1;   // an empty hotbar slot, else one holding another of my blocks, else 8 (7 if 8 is the water bucket)
                for (int k = 0; k < 9 && h < 0; k++) if (inv.getItem(k).isEmpty()) h = k;
                for (int k = 0; k < 9 && h < 0; k++) if (blocks.contains(Perception.itemName(inv.getItem(k)))) h = k;
                if (h < 0) h = Perception.itemName(inv.getItem(8)).equals("water_bucket") ? 7 : 8;
                mc.gameMode.handleContainerInput(pl.inventoryMenu.containerId, i, h, net.minecraft.world.inventory.ContainerInput.SWAP, pl);
                Controller.press(mc.options.keyHotbarSlots[h]);
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ aiming
    /** where to look so the crosshair lands on a face that puts a block into this cell — checked with the game's own
     *  crosshair ray (blocks, then entities in the way) at the rotation it would have. Null if there's none from here. */
    Aim findAim(Minecraft mc, LocalPlayer pl, Cell c) {
        BlockPos cell = c.pos;
        if (pl.getBoundingBox().intersects(new AABB(cell))) { why = "I'm still in the cell " + cell.toShortString(); return null; }
        for (Entity e : mc.level.getEntities(pl, new AABB(cell), e -> e.blocksBuilding && !e.isSpectator())) { why = "a " + Perception.entityName(e) + " is in the way"; return null; }
        Vec3 eye = pl.getEyePosition();
        double reach = pl.blockInteractionRange() - 0.05;
        List<Direction> order = new ArrayList<>();
        if (c.kind == Kind.TOP) order.add(Direction.DOWN);
        order.add(dir.getOpposite()); order.add(Direction.DOWN); order.add(dir.getClockWise()); order.add(dir.getCounterClockWise()); order.add(dir); order.add(Direction.UP);
        float y0 = pl.getYRot(), p0 = pl.getXRot();
        try {
            Set<Direction> done = EnumSet.noneOf(Direction.class);
            for (Direction f : order) {
                if (!done.add(f)) continue;
                BlockPos sp = cell.relative(f);
                if (!support(mc, sp)) continue;
                Direction face = f.getOpposite();
                Vec3 fc = Vec3.atCenterOf(cell).add(f.getStepX() * 0.5, f.getStepY() * 0.5, f.getStepZ() * 0.5);
                if (eye.subtract(fc).dot(new Vec3(face.getStepX(), face.getStepY(), face.getStepZ())) <= 0.01) continue;   // I'm behind that face
                for (Vec3 pt : points(cell, f, eye)) {
                    if (eye.distanceTo(pt) > reach) continue;
                    Vec3 d = pt.subtract(eye);
                    float yaw = yawOf(d.x, d.z), pitch = (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
                    pl.setYRot(yaw); pl.setXRot(pitch);
                    if (hits(pl.raycastHitResult(1f, pl), sp, face)) return new Aim(yaw, pitch, sp, face);
                }
            }
        } finally { pl.setYRot(y0); pl.setXRot(p0); }
        if (why.isEmpty() || why.startsWith("I'm still") || why.startsWith("a ")) why = "no face of a block next to " + cell.toShortString() + " in sight and reach";
        return null;
    }

    static boolean hits(HitResult hr, BlockPos support, Direction face) {
        return hr instanceof BlockHitResult bh && hr.getType() == HitResult.Type.BLOCK && bh.getBlockPos().equals(support) && bh.getDirection() == face;
    }

    /** points on the face between the cell and its support (f: from the cell toward the support): in line with my eyes
     *  sideways and along the bridge where the face allows it (so I keep looking straight back or straight down), and a
     *  few spots spread over it in case that one is hidden */
    static List<Vec3> points(BlockPos cell, Direction f, Vec3 eye) {
        Direction.Axis axis = f.getAxis();
        double[][] opts = new double[3][];
        for (Direction.Axis ax : Direction.Axis.values()) {
            double lo = cell.get(ax);
            if (ax == axis) opts[ax.ordinal()] = new double[]{lo + (f.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1 : 0)};
            else if (ax == Direction.Axis.Y) opts[ax.ordinal()] = new double[]{lo + 0.5, lo + 0.3, lo + 0.7, lo + 0.12, lo + 0.88};
            else opts[ax.ordinal()] = new double[]{lo + Mth.clamp(eye.get(ax) - lo, 0.08, 0.92), lo + 0.5, lo + 0.25, lo + 0.75};
        }
        List<Vec3> out = new ArrayList<>();
        for (double x : opts[0]) for (double y : opts[1]) for (double z : opts[2]) out.add(new Vec3(x, y, z));
        return out;
    }

    // ------------------------------------------------------------------ the hands
    void keys(Minecraft mc, boolean fwd, boolean back, boolean left, boolean right, boolean jump, boolean sneak, boolean sprint) {
        Controller.key(mc, "forward").setDown(fwd); Controller.key(mc, "back").setDown(back);
        Controller.key(mc, "left").setDown(left); Controller.key(mc, "right").setDown(right);
        Controller.key(mc, "jump").setDown(jump); Controller.key(mc, "sneak").setDown(sneak); Controller.key(mc, "sprint").setDown(sprint);
        Controller.key(mc, "use").setDown(false); Controller.key(mc, "attack").setDown(false);
    }

    /** move along the bridge (iA: +1 ahead, -1 back) and sideways toward its middle (iL), with whichever keys do that
     *  from where I'm facing now */
    void move(Minecraft mc, LocalPlayer pl, int iA, int iL, boolean jump, boolean sneak, boolean sprint) {
        double wx = iA * dx + iL * lx, wz = iA * dz + iL * lz;
        int bf = 0, bs = 0;
        if (wx != 0 || wz != 0) {
            double n = Math.hypot(wx, wz); wx /= n; wz /= n;
            float yr = pl.getYRot() * Mth.DEG_TO_RAD; double sin = Mth.sin(yr), cos = Mth.cos(yr), best = 0.6;
            for (int f = -1; f <= 1; f++) for (int s = -1; s <= 1; s++) {
                if (f == 0 && s == 0) continue;
                double vx = s * cos - f * sin, vz = f * cos + s * sin, m = Math.hypot(vx, vz);
                double dot = (vx * wx + vz * wz) / m;
                if (dot > best + 1e-4) { best = dot; bf = f; bs = s; }
            }
        }
        keys(mc, bf > 0, bf < 0, bs > 0, bs < 0, jump, sneak, sprint && bf > 0 && bs == 0);
    }

    /** where I'll come down (along the bridge) if I press iA now (and nothing after), landing on height `surf` */
    double landing(LocalPlayer pl, double a, double v, int iA, boolean jump, double surf) {
        double y = pl.getY(), vy = pl.getDeltaMovement().y; boolean g = pl.onGround();
        double fr = g ? pl.level().getBlockState(pl.getOnPos()).getBlock().getFriction() * 0.91 : 0.91;
        for (int k = 0; k < 40; k++) {
            int in = k == 0 ? iA : 0;
            boolean groundTick = g && k == 0;
            if (groundTick && jump) vy = 0.42;
            v += in * 0.98 * (groundTick ? pl.getSpeed() : 0.02);
            a += v; y += vy;
            v *= groundTick ? fr : 0.91; vy = (vy - 0.08) * 0.98;
            if (groundTick && !jump) return a + v * fr / (1 - fr);   // (not jumping: it's a slide on the ground)
            if (vy < 0 && y <= surf) return a;
        }
        return a;
    }
    int steer(LocalPlayer pl, double a, double v, boolean jump, double surf, double target) {
        int best = 0; double bd = 1e9;
        for (int in : new int[]{1, 0, -1}) { double d = Math.abs(landing(pl, a, v, in, jump, surf) - target); if (d < bd - 1e-3) { bd = d; best = in; } }
        return best;
    }

    // ------------------------------------------------------------------ every tick
    public String tick(Minecraft mc, LocalPlayer pl) {
        t++;
        if (t == 1) { String e = start(mc, pl); if (e != null) return e; }
        while (next < plan.size() && done(mc, plan.get(next).pos)) {
            if (!cheat) Perception.MAP.see(plan.get(next).pos, mc.level.getBlockState(plan.get(next).pos));
            next++; lastProgress = t;
        }
        Vec3 pos = pl.position();
        double a = along(pos), lat = lateral(pos), v = pl.getDeltaMovement().x * dx + pl.getDeltaMovement().z * dz;
        boolean onG = pl.onGround();
        int lastCol = plan.get(plan.size() - 1).col, col = Mth.clamp((int) Math.floor(a), 0, lastCol);
        // fell off: well below the bridge where I am
        int low = surface[col]; for (int k = Math.max(0, col - 1); k <= Math.min(lastCol, col + 1); k++) low = Math.min(low, surface[k]);
        if (pl.getY() < low - 1.6) return "fell off the bridge at " + pl.blockPosition().toShortString() + " (" + placed + " placed)";
        if (t - lastProgress > 120 && next < plan.size()) return "stuck at " + next + "/" + plan.size() + ": " + why;
        if (t > 300 + 40 * plan.size()) return "timeout (" + next + "/" + plan.size() + ")";

        Cell c = next < plan.size() ? plan.get(next) : null;
        int iL = Math.abs(lat) > 0.15 ? (lat > 0 ? -1 : 1) : 0;
        if (c == null) {   // all down: stop on the last column without sliding off its end
            if (!onG) { aimAt(mc, pl, yawBack, 75f); move(mc, pl, 0, iL, false, false, false); return null; }
            double fr = pl.level().getBlockState(pl.getOnPos()).getBlock().getFriction() * 0.91, stop = a + v * fr / (1 - fr);
            double end = lastCol + 1;
            int iA = stop > end - 0.3 ? -1 : stop < lastCol + 0.3 ? 1 : 0;
            aimAt(mc, pl, yawBack, 75f);
            move(mc, pl, iA, iL, false, stop > end - 0.45, false);
            if (Math.abs(v) < 0.005 && t > 2) return result(mc, pl, a);
            return null;
        }
        if (!ensureBlock(mc, pl)) return "out of " + String.join(" and ", blocks) + " after " + placed + " — at " + pl.blockPosition().toShortString();

        Aim aim = findAim(mc, pl, c);
        int ahead = lastCol - col;
        boolean tallAhead = true; for (int k = col; k <= Math.min(lastCol, col + 3); k++) tallAhead &= tall[k];
        boolean fast = mode.equals("fast") && run == 0 && ahead >= 6 && tallAhead && pl.getFoodData().getFoodLevel() > 6;
        boolean sneak = mode.equals("safe");
        if (fast && onG) {   // the jump: face ahead, sprint-jump (no block this tick: the crosshair can't reach back)
            aimAt(mc, pl, yawFwd, 25f);
            move(mc, pl, 1, iL, true, false, true);
            trace(pl, "jump");
            return null;
        }
        if (fast && aim == null) {   // in the air with nothing due: keep the sprint going, facing ahead
            aimAt(mc, pl, yawFwd, 25f);
            move(mc, pl, 1, iL, false, false, true);
            trace(pl, "air, sprint");
            return null;
        }
        int iA = 1; boolean jump = false;
        if (c.kind == Kind.TOP) {   // a step: jump, and put it under my feet once they're above it
            jump = onG;
            boolean climbOn = next + 1 < plan.size() && plan.get(next + 1).kind == Kind.FILLER;
            iA = steer(pl, a, v, jump, c.pos.getY() + 1, climbOn ? c.col + 1.15 : c.col + 0.5);
        } else if (c.kind == Kind.FILLER && !onG) {   // coming down onto the step just laid: get past its front edge first
            iA = steer(pl, a, v, false, c.pos.getY() + 1, c.col + 0.15);
        } else if (aim == null && onG && a > c.col - 0.12) sneak = true;   // at the edge and can't place yet: don't walk off
        boolean clicked = false;
        if (aim != null) clicked = place(mc, pl, aim);
        else if (c.kind == Kind.TOP) aimAt(mc, pl, yawBack, 89f);
        else {   // the ninja-bridge look: straight back and steeply down, so the edge's side face slides under the crosshair
                 // as my eyes pass ~0.2 m beyond it (the moment to click; past 0.3 m I'd be off the edge)
            double h = pl.getEyePosition().y - (c.pos.getY() + 1);
            aimAt(mc, pl, yawBack, (float) Math.toDegrees(Math.atan2(h + 0.5, 0.2)));
        }
        if (!clicked && aim != null && !cheat && onG && c.kind != Kind.TOP && a > c.col - 0.12) sneak = true;   // (the hand isn't there yet)
        move(mc, pl, iA, iL, jump, sneak, false);
        trace(pl, c.kind + " " + c.pos.toShortString() + " iA=" + iA + (jump ? " jump" : "") + (sneak ? " sneak" : "") + (clicked ? " CLICK" : aim != null ? " aim" : " (" + why + ")")
                + " keys " + (Controller.key(mc, "forward").isDown() ? "W" : "") + (Controller.key(mc, "back").isDown() ? "S" : "") + (Controller.key(mc, "left").isDown() ? "A" : "") + (Controller.key(mc, "right").isDown() ? "D" : ""));
        return null;
    }

    /** turn: at once in cheat mode, at a hand's speed otherwise */
    void aimAt(Minecraft mc, LocalPlayer pl, float yaw, float pitch) {
        if (cheat) { pl.setYRot(pl.getYRot() + Mth.wrapDegrees(yaw - pl.getYRot())); pl.setXRot(pitch); Controller.targetYaw = null; Controller.targetPitch = null; }
        else Controller.lookAngles(yaw, pitch);
    }

    /** cheat mode: snap onto the aim and click. Honest: click only if the crosshair is already on a face that works
     *  (and hold the view still for the click), else keep turning toward it */
    boolean place(Minecraft mc, LocalPlayer pl, Aim aim) {
        if (cheat) {
            aimAt(mc, pl, aim.yaw, aim.pitch);
            if (!hits(pl.raycastHitResult(1f, pl), aim.support, aim.face)) { why = "the aim didn't hold"; return false; }
        } else {
            HitResult hr = pl.raycastHitResult(1f, pl);
            boolean ok = hr instanceof BlockHitResult bh && hr.getType() == HitResult.Type.BLOCK
                    && bh.getBlockPos().relative(bh.getDirection()).equals(plan.get(next).pos) && support(mc, bh.getBlockPos());
            if (!ok) { Controller.lookAngles(aim.yaw, aim.pitch); why = "turning onto the edge"; return false; }
            Controller.targetYaw = null; Controller.targetPitch = null;
        }
        if (!Controller.click(mc, "use")) { why = "clicking as fast as a hand can"; return false; }
        clickedInto.add(plan.get(next).pos);
        placed++; return true;
    }

    String result(Minecraft mc, LocalPlayer pl, double a) {
        Map<String, Integer> now = counts(pl); List<String> used = new ArrayList<>();
        for (String b : blocks) { int u = have0.getOrDefault(b, 0) - now.getOrDefault(b, 0); if (u > 0) used.add(b + "×" + u); }
        double dist = a - a0, secs = t / 20.0;
        int cols = plan.get(plan.size() - 1).col;
        return String.format(Locale.ROOT, "built %d column%s %s (%s) in %.1f s of game time: %.1f m/s along the bridge%s — standing at %s%s",
                cols, cols == 1 ? "" : "s", run > 0 ? "climbing 1 in " + run : "flat", used.isEmpty() ? "nothing new placed" : String.join(", ", used),
                secs, dist / secs, run > 0 ? String.format(Locale.ROOT, ", %.1f m up", pl.getY() - (origin.getY() + 1)) : "",
                pl.blockPosition().toShortString(), notes.isEmpty() ? "" : "; " + String.join("; ", notes));
    }
}
