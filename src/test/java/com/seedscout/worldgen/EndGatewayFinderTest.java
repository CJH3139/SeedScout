package com.seedscout.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class EndGatewayFinderTest {
    private static SeedWorld world;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestRegistryBootstrap.bindVanillaTags();
        world = SeedWorld.create(1L, Dimension.END);
    }

    @Test
    void gatewaysAreTwentyDistinctSpotsOnTheRing() {
        List<BlockPos> gateways = EndGatewayFinder.gateways(1L);
        assertEquals(EndGatewayFinder.COUNT, gateways.size());
        assertEquals(EndGatewayFinder.COUNT, new HashSet<>(gateways).size());
        for (BlockPos pos : gateways) {
            double r = Math.sqrt((double) pos.getX() * pos.getX() + (double) pos.getZ() * pos.getZ());
            assertTrue(Math.abs(r - EndGatewayFinder.RING_RADIUS) < 2, "radius " + r);
            assertEquals(EndGatewayFinder.GATEWAY_Y, pos.getY());
        }
    }

    @Test
    void orderDependsOnTheSeed() {
        assertEquals(EndGatewayFinder.gateways(1L), EndGatewayFinder.gateways(1L));
        assertNotEquals(EndGatewayFinder.gateways(1L), EndGatewayFinder.gateways(2L));
    }

    @Test
    void gatewayIsAFeatureOfTheEnd() {
        assertTrue(world.featureIds().containsAll(EndGatewayFinder.IDS));
        assertTrue(world.isFeature(EndGatewayFinder.GATEWAY));
    }

    @Test
    void everyGatewayShowsUpInItsChunk() {
        for (BlockPos pos : EndGatewayFinder.gateways(1L)) {
            var hits = world.featuresInChunk(EndGatewayFinder.GATEWAY, pos.getX() >> 4, pos.getZ() >> 4);
            assertTrue(hits.stream().anyMatch(h -> h.blockX() == pos.getX() && h.blockZ() == pos.getZ()), pos.toString());
        }
    }

    @Test
    void searchFindsEveryGatewayAndExitAndMatchesTheChunkScan() {
        List<FeatureFinder.FeatureHit> found = world.findFeatures(EndGatewayFinder.GATEWAY, 0, 0, 1400, 20).stream()
                .filter(h -> !h.featureId().equals(EndGatewayFinder.RETURN)).toList();
        assertEquals(EndGatewayFinder.COUNT * 2, found.size());
        assertEquals(EndGatewayFinder.COUNT, found.stream().filter(h -> h.featureId().equals(EndGatewayFinder.EXIT)).count());
        HashSet<FeatureFinder.FeatureHit> scanned = new HashSet<>();
        for (int cx = -90; cx <= 90; cx++) {
            for (int cz = -90; cz <= 90; cz++) scanned.addAll(world.featuresInChunk(EndGatewayFinder.GATEWAY, cx, cz));
        }
        scanned.removeIf(h -> h.featureId().equals(EndGatewayFinder.RETURN));
        assertEquals(new HashSet<>(found), scanned);
        assertTrue(world.findFeatures(EndGatewayFinder.GATEWAY, 20000, 20000, 2000, 20).stream()
                .allMatch(h -> h.featureId().equals(EndGatewayFinder.RETURN)));
    }

    @Test
    void returnGatewaysSitOnEndHighlandsTerrainAndAreAllListed() {
        List<FeatureFinder.FeatureHit> found = world.findFeatures(EndGatewayFinder.GATEWAY, 0, 0, 10000, 20);
        List<FeatureFinder.FeatureHit> returns = found.stream()
                .filter(h -> h.featureId().equals(EndGatewayFinder.RETURN)).toList();
        assertTrue(returns.size() > 20, "only " + returns.size() + " return gateways");
        for (FeatureFinder.FeatureHit hit : returns) {
            assertTrue(hasGroundBelow(hit), "floating " + hit);
            assertTrue(Math.sqrt((double) hit.blockX() * hit.blockX() + (double) hit.blockZ() * hit.blockZ()) > 900, hit.toString());
        }
        HashSet<FeatureFinder.FeatureHit> scanned = new HashSet<>();
        for (int cx = -40; cx <= 40; cx++) {
            for (int cz = -40; cz <= 40; cz++) scanned.addAll(world.featuresInChunk(EndGatewayFinder.GATEWAY, cx, cz));
        }
        HashSet<FeatureFinder.FeatureHit> near = new HashSet<>(world.findFeatures(EndGatewayFinder.GATEWAY, 0, 0, 40 * 16, 20));
        assertEquals(scanned.stream().filter(h -> h.featureId().equals(EndGatewayFinder.RETURN)).count(),
                near.stream().filter(h -> h.featureId().equals(EndGatewayFinder.RETURN)).count());
    }

    private static boolean hasGroundBelow(FeatureFinder.FeatureHit hit) {
        var reader = world.terrain().reader();
        for (int dy = 4; dy <= 10; dy++) {
            if (!reader.get(hit.blockX(), hit.blockY() - dy, hit.blockZ()).isAir()) return true;
        }
        return false;
    }

    @Test
    void fiftyKSearchFinishesInReasonableTime() {
        List<FeatureFinder.FeatureHit> found = assertTimeoutPreemptively(Duration.ofSeconds(120),
                () -> world.findFeatures(EndGatewayFinder.GATEWAY, 0, 0, 50000, 20));
        assertTrue(found.size() > 1000);
    }

    // Real exits from vanilla's own search in generated worlds (EndGatewayAudit, -Dseedscout.audit=gateways).
    private static final String AUDITED_SEED_1 = "7,69,1087;810,67,-593;991,69,331;344,70,-1056;637,88,859;287,70,971;1152,68,0;"
            + "-993,67,326;-1137,55,-17;-337,68,-993;-977,68,-711;-596,69,860;-833,66,575;1023,70,-337;-593,66,-817;-977,69,-314;"
            + "27,55,-977;-324,79,1016;671,72,-929;936,68,655";
    private static final String AUDITED_SEED_2 = "667,76,895;-609,66,799;21,66,-1024;1048,70,-1;332,66,-1009;346,66,1032;-17,71,1005;"
            + "-330,78,-1019;-881,67,643;815,63,-625;607,67,-865;-881,79,-633;884,78,639;-993,68,335;-596,67,-833;944,49,-321;"
            + "991,84,307;-1025,75,-315;-417,75,1199;-1002,60,-17";

    @Test
    void exitsMatchVanillaInGeneratedWorlds() {
        assertExits(world, AUDITED_SEED_1);
        assertExits(SeedWorld.create(-7355034936747546298L, Dimension.END), AUDITED_SEED_2);
    }

    private static void assertExits(SeedWorld seedWorld, String audited) {
        String[] expected = audited.split(";");
        for (int i = 0; i < expected.length; i++) {
            String[] xyz = expected[i].split(",");
            BlockPos real = new BlockPos(Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2]));
            assertEquals(real, seedWorld.gatewayExit(i), "exit #" + i);
        }
    }
}
