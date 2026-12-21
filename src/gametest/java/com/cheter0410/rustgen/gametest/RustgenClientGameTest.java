package com.cheter0410.rustgen.gametest;

import com.cheter0410.rustgen.Rustgen;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Creates a singleplayer world, visits new terrain in every dimension and checks that the
 * integrated server generated it with the native library.
 */
public final class RustgenClientGameTest implements FabricClientGameTest {

    private static final Logger LOGGER = LoggerFactory.getLogger("rustgen-gametest");

    @Override
    public void runTest(ClientGameTestContext context) {
        boolean off = "off".equalsIgnoreCase(System.getProperty("rustgen.mode", "native"));
        try (TestSingleplayerContext world = context.worldBuilder().create()) {
            world.getServer().runCommand("gamerule send_command_feedback false");
            world.getConnection().waitForChunksRender();
            long start = Rustgen.nativeChunks();
            visit(context, world, "minecraft:overworld", 3000, 3000);
            visit(context, world, "minecraft:the_nether", 800, -800);
            visit(context, world, "minecraft:the_end", 1500, 1500);
            long generated = Rustgen.nativeChunks() - start;
            LOGGER.info("[rustgen-gametest] {} chunks filled natively", generated);
            if (off ? generated != 0 : generated == 0) {
                throw new AssertionError("unexpected native chunk count " + generated + " with rustgen.mode=" + (off ? "off" : "native"));
            }
        }
    }

    private static void visit(ClientGameTestContext context, TestSingleplayerContext world, String dimension, int x, int z) {
        world.getServer().runCommand("execute in " + dimension + " run tp @a " + x + " 120 " + z);
        world.getConnection().waitForChunksRender();
        context.waitTicks(20);
    }
}
