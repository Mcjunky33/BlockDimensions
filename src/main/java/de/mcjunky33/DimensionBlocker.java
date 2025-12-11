package de.mcjunky33;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonIOException;
import com.google.gson.JsonSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.CommandDispatcher;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

public class DimensionBlocker implements ModInitializer {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final File CONFIG_FILE = new File("config/blockdimensions.json");

    public static boolean blockEnd = false;
    public static boolean blockNether = false;

    // Tracker für FireCharge: Spieler -> FireChargeUse
    private static class FireChargeUse {
        public ItemStack stack;
        public InteractionHand hand;
        public long timestamp;

        public FireChargeUse(ItemStack stack, InteractionHand hand) {
            this.stack = stack.copy();
            this.hand = hand;
            this.timestamp = System.currentTimeMillis();
        }
    }

    private final Map<ServerPlayer, FireChargeUse> fireChargeTracker = new HashMap<>();

    @Override
    public void onInitialize() {
        System.out.println("DimensionBlocker loaded (1.21.9)");

        loadConfig();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerCommands(dispatcher);
        });

        // UseBlockCallback für Enderauge und Portal-Trigger
        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (!world.isClientSide()) {
                InteractionResult result = tryBlockEnderEye(player, world, hitResult);
                if (result != InteractionResult.PASS) return result;

                trackFireCharge(player, hand);
            }
            return InteractionResult.PASS;
        });

        // ServerTick: permanent Portalblöcke zerstören
        ServerTickEvents.START_SERVER_TICK.register(server -> {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (blockNether) {
                    checkAndDestroyPortal(player);
                }
            }
        });
    }

    private void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("blocknether")
                        .requires(src -> src.hasPermission(2))
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> {
                                    blockNether = BoolArgumentType.getBool(ctx, "enabled");
                                    saveConfig();
                                    ctx.getSource().sendSuccess(
                                            () -> Component.literal("Nether block status: " + blockNether), true);
                                    return 1;
                                })
                        )
        );

        dispatcher.register(
                Commands.literal("blockend")
                        .requires(src -> src.hasPermission(2))
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> {
                                    blockEnd = BoolArgumentType.getBool(ctx, "enabled");
                                    saveConfig();
                                    ctx.getSource().sendSuccess(
                                            () -> Component.literal("End portal block status: " + blockEnd), true);
                                    return 1;
                                })
                        )
        );
    }

    // Enderauge blockieren
    private InteractionResult tryBlockEnderEye(Player player, Level world, BlockHitResult hit) {
        BlockPos pos = hit.getBlockPos();
        ItemStack stackInHand = player.getItemInHand(player.getUsedItemHand());

        if (stackInHand.is(Items.ENDER_EYE) &&
                world.getBlockState(pos).is(Blocks.END_PORTAL_FRAME)) {

            if (blockEnd) {
                player.displayClientMessage(Component.literal("The End Portal is not enabled!"), true);
                return InteractionResult.FAIL;
            }
        }
        return InteractionResult.PASS;
    }

    // Track FireCharge in Hand
    private void trackFireCharge(Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (stack.is(Items.FIRE_CHARGE) && player instanceof ServerPlayer sp) {
            fireChargeTracker.put(sp, new FireChargeUse(stack, hand));
        } else if (player instanceof ServerPlayer sp) {
            fireChargeTracker.remove(sp);
        }
    }

    // Prüft permanent Portalblöcke um Spieler und zerstört sie
    private void checkAndDestroyPortal(ServerPlayer player) {
        Level world = player.level();
        BlockPos playerPos = player.blockPosition();

        boolean portalFound = false;
        int radius = 5;

        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos pos = playerPos.offset(x, y, z);
                    if (world.getBlockState(pos).is(Blocks.NETHER_PORTAL)) {
                        world.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                        portalFound = true;
                    }
                }
            }
        }

        if (portalFound) {
            player.displayClientMessage(Component.literal("The Nether Portal is not enabled!"), true);

            FireChargeUse use = fireChargeTracker.get(player);
            boolean isSurvival = player.gameMode.getGameModeForPlayer() == GameType.SURVIVAL;

            if (use != null && isSurvival) {
                long now = System.currentTimeMillis();
                if (now - use.timestamp <= 1000) { // max 1 Sekunde alt
                    ItemStack stack = player.getItemInHand(use.hand);
                    if (stack.is(Items.FIRE_CHARGE)) {
                        stack.grow(1); // exakt 1 zurückgeben
                        player.setItemInHand(use.hand, stack);

                        // Hotbar/Inventar sofort aktualisieren
                        player.getInventory().setChanged();
                        if (player.containerMenu != null) {
                            player.containerMenu.broadcastChanges();
                        }
                    }
                }
            }

            // Flint & Steel Haltbarkeit +1
            ItemStack handStack = player.getItemInHand(use != null ? use.hand : InteractionHand.MAIN_HAND);
            if (handStack.is(Items.FLINT_AND_STEEL) && isSurvival) {
                handStack.setDamageValue(handStack.getDamageValue() - 1);
                player.setItemInHand(use != null ? use.hand : InteractionHand.MAIN_HAND, handStack);
            }

            fireChargeTracker.remove(player);
        }
    }

    // ----- Config Laden/Speichern -----
    private static void loadConfig() {
        if (!CONFIG_FILE.exists()) return;

        try (FileReader reader = new FileReader(CONFIG_FILE)) {
            ConfigData data = GSON.fromJson(reader, ConfigData.class);
            if (data != null) {
                blockEnd = data.blockEnd;
                blockNether = data.blockNether;
            }
        } catch (IOException | JsonSyntaxException | JsonIOException e) {
            System.err.println("Failed to load blockdimensions.json: " + e.getMessage());
        }
    }

    private static void saveConfig() {
        if (!CONFIG_FILE.getParentFile().exists()) CONFIG_FILE.getParentFile().mkdirs();

        ConfigData data = new ConfigData();
        data.blockEnd = blockEnd;
        data.blockNether = blockNether;

        try (FileWriter writer = new FileWriter(CONFIG_FILE)) {
            GSON.toJson(data, writer);
        } catch (IOException e) {
            System.err.println("Failed to save blockdimensions.json: " + e.getMessage());
        }
    }

    private static class ConfigData {
        boolean blockEnd = false;
        boolean blockNether = false;
    }
}
