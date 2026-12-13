package keystrokesmod.module.impl.player;

import keystrokesmod.event.PreMotionEvent;
import keystrokesmod.event.PreUpdateEvent;
import keystrokesmod.module.Module;
import keystrokesmod.module.ModuleManager;
import keystrokesmod.module.setting.impl.ButtonSetting;
import keystrokesmod.module.setting.impl.SliderSetting;
import keystrokesmod.utility.*;
import net.minecraft.block.BlockAir;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.network.play.client.C0APacketAnimation;
import net.minecraft.util.*;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import java.awt.Color;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Random;

/**
 * Telly Bridge Bypass Module for RavenBS++
 * 
 * Telly bridging technique: walk backwards, look down, jump and place blocks
 * under yourself while moving forward in the air.
 * 
 * Bypass strategies:
 * - Humanized rotation with GCD application (critical for GrimAC)
 * - Randomized placement timing with clusterization
 * - Edge placement with variation
 * - Motion synchronization with vanilla physics
 * - Micro-jitter in yaw to simulate hand movement
 */
public class TellyBridge extends Module {

    // Settings
    private final SliderSetting rotationMode;
    private final SliderSetting placeDelay;
    private final SliderSetting jumpDelay;
    private final SliderSetting pitchOffset;
    private final ButtonSetting edgePlace;
    private final ButtonSetting randomizeYaw;
    private final ButtonSetting humanizedCPS;
    private final ButtonSetting autoStart;
    private final ButtonSetting silentSwing;
    private final ButtonSetting autoSwap;
    private final ButtonSetting renderBlocks;
    private final ButtonSetting ghostTarget;
    private final ButtonSetting chromaColors;
    private final SliderSetting trailTime;
    private final SliderSetting fillAlpha;

    private final String[] rotationModes = new String[]{"None", "Legit", "Smooth", "Randomized"};

    private final Random random = new Random();
    private long lastPlaceTime = 0;
    private long lastJumpTime = 0;
    private int blocksPlaced = 0;
    private int consecutivePlaces = 0;
    private float targetYaw = 0f;
    private float targetPitch = 82.5f;
    private float yawJitter = 0f;
    private float pitchJitter = 0f;
    private boolean shouldBridge = false;
    private boolean hasJumped = false;
    private boolean wasInAir = false;
    private int airTicks = 0;
    private int groundTicks = 0;
    private double startY = -1;

    // Soup-API-style visuals: recently placed blocks with fade-out, + ghost target
    private final Map<BlockPos, Long> placedTrail = new HashMap<>();
    private BlockPos lastTargetPos = null;
    private long lastTargetTime = 0L;

    // Constants for bypass
    private static final float BASE_PITCH = 82.5f;
    private static final float PITCH_VARIATION = 3.0f;
    private static final float YAW_JITTER_RANGE = 2.0f;
    private static final int MIN_PLACE_DELAY = 65;
    private static final int MAX_PLACE_DELAY = 140;
    private static final int CLUSTER_SIZE = 4;
    private static final float GCD_FACTOR = 0.005f;

    public TellyBridge() {
        super("TellyBridge", category.player);
        this.registerSetting(rotationMode = new SliderSetting("Rotation", 2, rotationModes));
        this.registerSetting(placeDelay = new SliderSetting("Place delay", 85, 60, 150, 1));
        this.registerSetting(jumpDelay = new SliderSetting("Jump delay", 2, 0, 8, 1));
        this.registerSetting(pitchOffset = new SliderSetting("Pitch offset", 0, -5, 5, 0.1));
        this.registerSetting(edgePlace = new ButtonSetting("Edge place", true));
        this.registerSetting(randomizeYaw = new ButtonSetting("Randomize yaw", true));
        this.registerSetting(humanizedCPS = new ButtonSetting("Humanized CPS", true));
        this.registerSetting(autoStart = new ButtonSetting("Auto start", true));
        this.registerSetting(silentSwing = new ButtonSetting("Silent swing", false));
        this.registerSetting(autoSwap = new ButtonSetting("Auto swap", true));
        this.registerSetting(renderBlocks = new ButtonSetting("Render blocks", true));
        this.registerSetting(ghostTarget = new ButtonSetting("Ghost target", true));
        this.registerSetting(chromaColors = new ButtonSetting("Chroma colors", true));
        this.registerSetting(trailTime = new SliderSetting("Trail time (ms)", 400, 100, 1500, 25));
        this.registerSetting(fillAlpha = new SliderSetting("Fill alpha", 90, 0, 255, 5));
    }

    @Override
    public void onEnable() {
        shouldBridge = false;
        hasJumped = false;
        wasInAir = false;
        blocksPlaced = 0;
        consecutivePlaces = 0;
        airTicks = 0;
        groundTicks = 0;
        startY = -1;
        yawJitter = 0f;
        pitchJitter = 0f;
        targetYaw = mc.thePlayer != null ? mc.thePlayer.rotationYaw : 0f;
    }

    @Override
    public void onDisable() {
        shouldBridge = false;
        hasJumped = false;
        placedTrail.clear();
        lastTargetPos = null;
    }

    @SubscribeEvent
    public void onPreUpdate(PreUpdateEvent e) {
        if (!Utils.nullCheck()) return;

        // Track air/ground ticks
        if (mc.thePlayer.onGround) {
            airTicks = 0;
            groundTicks++;
        } else {
            airTicks++;
            groundTicks = 0;
        }

        // Auto-start logic: when walking backwards over void
        if (autoStart.isToggled()) {
            if (Keyboard.isKeyDown(mc.gameSettings.keyBindBack.getKeyCode()) && !shouldBridge) {
                if (isOverVoid() && mc.thePlayer.onGround) {
                    shouldBridge = true;
                    startY = mc.thePlayer.posY;
                }
            }
            // Stop if we landed safely
            if (shouldBridge && mc.thePlayer.onGround && !isOverVoid() && airTicks == 0) {
                shouldBridge = false;
                startY = -1;
            }
        }
    }

    @SubscribeEvent
    public void onPreMotion(PreMotionEvent e) {
        if (!Utils.nullCheck()) return;
        if (!shouldBridge && !isEnabled()) return;

        // Manual mode: toggle with keybind
        if (!autoStart.isToggled() && isEnabled()) {
            shouldBridge = true;
        }

        if (!shouldBridge) return;

        // Check if holding blocks
        if (!hasBlocks()) {
            if (autoSwap.isToggled()) {
                swapToBlocks();
            }
            if (!hasBlocks()) return;
        }

        // 1. Handle rotation (CRITICAL for bypass)
        handleRotation(e);

        // 2. Handle jump timing
        handleJump();

        // 3. Handle block placement
        handlePlace();

        // 4. Handle motion
        handleMotion();
    }

    private void handleRotation(PreMotionEvent e) {
        float baseYaw = mc.thePlayer.rotationYaw;
        float basePitch = BASE_PITCH + (float) pitchOffset.getInput();

        switch ((int) rotationMode.getInput()) {
            case 0: // None
                return;

            case 1: // Legit - gradual look down
                if (mc.thePlayer.rotationPitch > 60f) {
                    basePitch = smoothPitch(mc.thePlayer.rotationPitch, basePitch + getRandomPitch());
                } else {
                    basePitch = 75f + getRandomPitch();
                }
                break;

            case 2: // Smooth - interpolated with GCD
                basePitch = applyGcd(basePitch + getRandomPitch(), true);
                if (randomizeYaw.isToggled()) {
                    updateYawJitter();
                    baseYaw = applyGcd(baseYaw + yawJitter, false);
                }
                break;

            case 3: // Randomized - maximum humanization
                basePitch = basePitch + getRandomPitch() + yawJitter * 0.2f;
                updateYawJitter();
                updatePitchJitter();
                basePitch += pitchJitter;
                baseYaw += yawJitter;
                basePitch = applyGcd(basePitch, true);
                baseYaw = applyGcd(baseYaw, false);
                break;
        }

        // Clamp pitch
        basePitch = MathHelper.clamp_float(basePitch, 75f, 89f);

        e.setRotations(baseYaw, basePitch);
        targetYaw = baseYaw;
        targetPitch = basePitch;
    }

    private void handleJump() {
        if (!mc.thePlayer.onGround) return;
        if (hasJumped) return;
        if (airTicks > 0) return;

        // Telly bridge: jump AFTER placing block, not before
        // But we need to be moving backwards to start
        boolean movingBack = Keyboard.isKeyDown(mc.gameSettings.keyBindBack.getKeyCode());

        if (movingBack && groundTicks > (int) jumpDelay.getInput()) {
            // Check if we have a block below or just placed one
            BlockPos below = new BlockPos(mc.thePlayer.posX, mc.thePlayer.posY - 1, mc.thePlayer.posZ);
            boolean solidBelow = !mc.theWorld.isAirBlock(below);

            if (solidBelow || blocksPlaced > 0) {
                mc.thePlayer.jump();
                hasJumped = true;
                lastJumpTime = System.currentTimeMillis();

                // Slight forward boost when jumping (vanilla-like)
                float yaw = mc.thePlayer.rotationYaw * 0.017453292f;
                mc.thePlayer.motionX -= MathHelper.sin(yaw) * 0.02;
                mc.thePlayer.motionZ += MathHelper.cos(yaw) * 0.02;
            }
        }
    }

    private void handlePlace() {
        if (!canPlace()) return;

        // Find position to place
        BlockPos placePos = getPlacePosition();
        if (placePos == null) return;

        // Get hit vector (edge or center)
        Vec3 hitVec = getHitVec(placePos);
        EnumFacing facing = EnumFacing.UP;

        // Find valid facing
        for (EnumFacing f : EnumFacing.values()) {
            BlockPos offset = placePos.offset(f);
            if (!mc.theWorld.isAirBlock(offset)) {
                facing = f.getOpposite();
                break;
            }
        }

        ItemStack heldItem = mc.thePlayer.getHeldItem();
        if (heldItem == null || !(heldItem.getItem() instanceof ItemBlock)) return;

        // Visuals: remember the target position for the ghost block overlay
        this.lastTargetPos = placePos;
        this.lastTargetTime = System.currentTimeMillis();

        // Place the block
        if (mc.playerController.onPlayerRightClick(
                mc.thePlayer,
                mc.theWorld,
                heldItem,
                placePos.offset(facing),
                facing.getOpposite(),
                hitVec
        )) {
            // Animation
            if (silentSwing.isToggled()) {
                mc.thePlayer.sendQueue.addToSendQueue(new C0APacketAnimation());
            } else {
                mc.thePlayer.swingItem();
            }

            lastPlaceTime = System.currentTimeMillis();
            blocksPlaced++;
            consecutivePlaces++;

            // Visuals: remember placed block for the fading trail
            this.placedTrail.put(placePos, System.currentTimeMillis());

            // Humanized CPS: occasional pause after cluster
            if (humanizedCPS.isToggled() && consecutivePlaces >= CLUSTER_SIZE) {
                if (random.nextFloat() < 0.15f) {
                    consecutivePlaces = 0;
                }
            }
        }
    }

    private void handleMotion() {
        if (!mc.thePlayer.onGround && hasJumped) {
            // In air: ensure we're looking down and moving slightly forward
            if (mc.thePlayer.motionY < -0.1) {
                // Falling - prepare for next place
                hasJumped = false;
            }
        }

        // Reset jump flag when landing
        if (mc.thePlayer.onGround && wasInAir) {
            hasJumped = false;
            consecutivePlaces = 0;
        }

        wasInAir = !mc.thePlayer.onGround;
    }

    // ============ UTILITY METHODS ============

    private boolean canPlace() {
        long currentTime = System.currentTimeMillis();
        int delay = getPlaceDelay();
        return (currentTime - lastPlaceTime) >= delay;
    }

    private int getPlaceDelay() {
        int base = (int) placeDelay.getInput();
        if (!humanizedCPS.isToggled()) return base;

        // Humanized: cluster placement + random pauses
        int variation = random.nextInt(25) - 12;

        // Occasional micro-pause (like a real player)
        if (random.nextFloat() < 0.06f) {
            variation += 35;
        }

        // Slower after many consecutive places
        if (consecutivePlaces > CLUSTER_SIZE) {
            variation += 20;
        }

        return MathHelper.clamp_int(base + variation, MIN_PLACE_DELAY, MAX_PLACE_DELAY);
    }

    private BlockPos getPlacePosition() {
        // Find block position below player
        int x = (int) Math.floor(mc.thePlayer.posX);
        int y = (int) Math.floor(mc.thePlayer.posY - 1);
        int z = (int) Math.floor(mc.thePlayer.posZ);

        BlockPos pos = new BlockPos(x, y, z);

        // If there's already a block, look ahead
        if (!mc.theWorld.isAirBlock(pos)) {
            // Try positions in movement direction
            float yaw = mc.thePlayer.rotationYaw * 0.017453292f;
            int dx = (int) Math.round(-MathHelper.sin(yaw));
            int dz = (int) Math.round(MathHelper.cos(yaw));

            BlockPos ahead = pos.add(dx, 0, dz);
            if (mc.theWorld.isAirBlock(ahead)) {
                return ahead;
            }
        }

        return mc.theWorld.isAirBlock(pos) ? pos : null;
    }

    private Vec3 getHitVec(BlockPos pos) {
        if (!edgePlace.isToggled()) {
            return new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        }

        // Edge placement with variation
        double offset = 0.3 + random.nextDouble() * 0.2;
        double x = pos.getX() + 0.5 + (random.nextDouble() - 0.5) * offset;
        double y = pos.getY() + 1.0;
        double z = pos.getZ() + 0.5 + (random.nextDouble() - 0.5) * offset;
        return new Vec3(x, y, z);
    }

    private boolean isOverVoid() {
        BlockPos pos = new BlockPos(mc.thePlayer.posX, mc.thePlayer.posY - 1, mc.thePlayer.posZ);
        for (int i = 0; i < 5; i++) {
            if (!mc.theWorld.isAirBlock(pos.down(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean hasBlocks() {
        ItemStack held = mc.thePlayer.getHeldItem();
        return held != null && held.getItem() instanceof ItemBlock;
    }

    private void swapToBlocks() {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.thePlayer.inventory.getStackInSlot(i);
            if (stack != null && stack.getItem() instanceof ItemBlock) {
                mc.thePlayer.inventory.currentItem = i;
                return;
            }
        }
    }

    // ============ ROTATION UTILITIES ============

    private float applyGcd(float target, boolean isPitch) {
        float current = isPitch ? mc.thePlayer.rotationPitch : mc.thePlayer.rotationYaw;
        float sensitivity = mc.gameSettings.mouseSensitivity * 0.6f + 0.2f;
        float gcd = sensitivity * sensitivity * sensitivity * 1.2f + 0.01f;

        float delta = target - current;
        delta = Math.round(delta / gcd) * gcd;
        return current + delta;
    }

    private float smoothPitch(float current, float target) {
        float diff = target - current;
        return current + diff * 0.3f;
    }

    private float getRandomPitch() {
        return (random.nextFloat() - 0.5f) * PITCH_VARIATION;
    }

    private void updateYawJitter() {
        if (randomizeYaw.isToggled() && blocksPlaced % 2 == 0) {
            yawJitter = (random.nextFloat() - 0.5f) * YAW_JITTER_RANGE;
        }
    }

    private void updatePitchJitter() {
        pitchJitter = (random.nextFloat() - 0.5f) * 0.5f;
    }

    // ============ VISUALS (Soup-API style) ============

    @SubscribeEvent
    public void onRenderWorld(RenderWorldLastEvent ev) {
        if (!renderBlocks.isToggled()) return;
        if (mc.thePlayer == null || mc.theWorld == null) return;

        long now = System.currentTimeMillis();
        long trailMs = (long) trailTime.getInput();

        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glShadeModel(GL11.GL_SMOOTH);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11.glDepthMask(false);

        // 1. Fading trail of recently placed blocks
        Iterator<Map.Entry<BlockPos, Long>> it = this.placedTrail.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Long> entry = it.next();
            double age = (double) (now - entry.getValue()) / (double) trailMs;
            if (age >= 1.0D) {
                it.remove();
                continue;
            }
            BlockPos pos = entry.getKey();
            if (mc.theWorld.getBlockState(pos).getBlock() instanceof BlockAir) {
                it.remove();
                continue;
            }
            float fade = (float) (1.0D - age);
            renderBlockOverlay(pos, fade, false);
        }

        // 2. Ghost target block (current placement aim)
        if (ghostTarget.isToggled() && this.lastTargetPos != null) {
            double age = (double) (now - this.lastTargetTime) / 250.0D;
            if (age < 1.0D) {
                renderBlockOverlay(this.lastTargetPos, (float) (1.0D - age), true);
            }
        }

        GL11.glDepthMask(true);
        GL11.glEnable(GL11.GL_CULL_FACE);
        GL11.glEnable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_ALPHA_TEST);
    }

    private void renderBlockOverlay(BlockPos pos, float fade, boolean ghost) {
        double px = pos.getX() - mc.getRenderManager().viewerPosX;
        double py = pos.getY() - mc.getRenderManager().viewerPosY;
        double pz = pos.getZ() - mc.getRenderManager().viewerPosZ;

        int rgb = chromaColors.isToggled() ? Utils.getChroma(2L, ghost ? 600L : 0L)
                : new Color(94, 167, 255).getRGB();
        int outlineCol = withAlpha(rgb, (int) (230 * fade));
        int fillCol = withAlpha(rgb, (int) (fillAlpha.getInput() * fade));

        AxisAlignedBB bb = new AxisAlignedBB(px, py, pz, px + 1.0D, py + 1.0D, pz + 1.0D);
        if (ghost) {
            double g = 0.002D;
            bb = bb.expand(g, g, g);
        }

        RenderUtils.glColor(fillCol);
        drawFilledBox(bb);
        RenderUtils.glColor(outlineCol);
        RenderUtils.drawBoundingBox(bb,
                (float) (rgb >> 16 & 255) / 255.0F,
                (float) (rgb >> 8 & 255) / 255.0F,
                (float) (rgb & 255) / 255.0F,
                fade);
    }

    private static int withAlpha(int rgb, int alpha) {
        alpha = Math.max(0, Math.min(255, alpha));
        return (alpha << 24) | (rgb & 0xFFFFFF);
    }

    private static void drawFilledBox(AxisAlignedBB bb) {
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex3d(bb.minX, bb.maxY, bb.minZ);
        GL11.glVertex3d(bb.maxX, bb.maxY, bb.minZ);
        GL11.glVertex3d(bb.maxX, bb.maxY, bb.maxZ);
        GL11.glVertex3d(bb.minX, bb.maxY, bb.maxZ);
        GL11.glVertex3d(bb.minX, bb.minY, bb.minZ);
        GL11.glVertex3d(bb.minX, bb.minY, bb.maxZ);
        GL11.glVertex3d(bb.maxX, bb.minY, bb.maxZ);
        GL11.glVertex3d(bb.maxX, bb.minY, bb.minZ);
        GL11.glVertex3d(bb.minX, bb.maxY, bb.minZ);
        GL11.glVertex3d(bb.minX, bb.minY, bb.minZ);
        GL11.glVertex3d(bb.maxX, bb.minY, bb.minZ);
        GL11.glVertex3d(bb.maxX, bb.maxY, bb.minZ);
        GL11.glVertex3d(bb.maxX, bb.maxY, bb.minZ);
        GL11.glVertex3d(bb.maxX, bb.minY, bb.minZ);
        GL11.glVertex3d(bb.maxX, bb.minY, bb.maxZ);
        GL11.glVertex3d(bb.maxX, bb.maxY, bb.maxZ);
        GL11.glVertex3d(bb.maxX, bb.maxY, bb.maxZ);
        GL11.glVertex3d(bb.maxX, bb.minY, bb.maxZ);
        GL11.glVertex3d(bb.minX, bb.minY, bb.maxZ);
        GL11.glVertex3d(bb.minX, bb.maxY, bb.maxZ);
        GL11.glVertex3d(bb.minX, bb.maxY, bb.maxZ);
        GL11.glVertex3d(bb.minX, bb.minY, bb.maxZ);
        GL11.glVertex3d(bb.minX, bb.minY, bb.minZ);
        GL11.glVertex3d(bb.minX, bb.maxY, bb.minZ);
        GL11.glEnd();
    }

    @Override
    public String getInfo() {
        return rotationModes[(int) rotationMode.getInput()];
    }
}
