package io.github.bluenova.deathroad.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.registry.tag.StructureTags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class DeathRoadCommand {

    // Background scan job queue
    private static final Deque<ScanJob> JOB_QUEUE = new ArrayDeque<>();
    private static final int SAMPLES_PER_TICK = 1; // tune this to avoid lag; how many locateStructure calls per tick
    // Store the latest scan results per player+world so /deathroad can use cached candidates quickly
    private static final Map<String, List<BlockPos>> LATEST_SCAN_RESULTS = new ConcurrentHashMap<>();

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(CommandManager.literal("deathroad")
                .executes(ctx -> run(ctx.getSource(), 5))
                .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 20))
                        .executes(ctx -> run(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "count"))))
                .then(CommandManager.literal("scan")
                        .executes(ctx -> scanCandidates(ctx.getSource(), 5))
                        .then(CommandManager.argument("scanCount", IntegerArgumentType.integer(1, 50))
                                .executes(ctx -> scanCandidates(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "scanCount")))))
        );
    }

    // Called every server tick from DeathRoad.onInitialize
    public static void tick(MinecraftServer server) {
        // Process a small amount of work from the head job
        ScanJob job = JOB_QUEUE.peekFirst();
        if (job == null) return;

        int samples = 0;
        while (samples < SAMPLES_PER_TICK && job.hasMoreWork()) {
            job.processNextSample(server);
            samples++;
        }

        if (!job.hasMoreWork()) {
            JOB_QUEUE.pollFirst();
            job.finish(server);
        }
    }

    private static int run(ServerCommandSource source, int count) {
        try {
            ServerPlayerEntity player = source.getPlayer();
            assert player != null;
            ServerWorld world = (ServerWorld) player.getWorld();
            BlockPos startPos = player.getBlockPos();

            // Try to use cached scan results if available to avoid blocking
            String cacheKey = player.getUuid().toString() + "|" + world.getRegistryKey().getValue().toString();
            List<BlockPos> chain;
            List<BlockPos> cached = LATEST_SCAN_RESULTS.get(cacheKey);
            if (cached != null && !cached.isEmpty()) {
                chain = buildChainFromCandidates(cached, startPos, count);
                // optionally clear cache so subsequent runs re-scan; keep it for now
            } else {
                // No cached results: enqueue a background scan job instead of blocking the server
                ScanJob job = new ScanJob(player.getUuid().toString(), world.getRegistryKey().getValue().toString(), startPos, Math.max(count, 5));
                JOB_QUEUE.addLast(job);
                player.sendMessage(Text.literal("No recent scan results. A background scan has been enqueued; wait for '[DeathRoad] Scan finished.' messages or run /deathroad after completion."), false);
                player.sendMessage(Text.literal("You can enqueue another scan with /deathroad scan."), false);
                return 1;
            }

            if (chain.isEmpty()) {
                player.sendMessage(Text.literal("No villages found within search radius."), false);
                return 1;
            }

            // Inform how many unique villages were found
            if (chain.size() < count) {
                player.sendMessage(Text.literal("Found " + chain.size() + " unique villages (requested " + count + ")"), false);
            } else {
                player.sendMessage(Text.literal("Found " + chain.size() + " unique villages."), false);
            }

            int i = 1;
            for (BlockPos pos : chain) {
                player.sendMessage(Text.literal("Village " + i + ": " + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()), false);
                i++;
            }

            return 1;
        } catch (Exception e) {
            source.sendError(Text.literal("An error occurred while locating villages: " + e.getMessage()));
            return 0;
        }
    }

    // Diagnostic: enqueue the collector job and return immediately
    private static int scanCandidates(ServerCommandSource source, int desiredCount) {
        try {
            ServerPlayerEntity player = source.getPlayer();
            assert player != null;
            ServerWorld world = (ServerWorld) player.getWorld();
            BlockPos startPos = player.getBlockPos();

            // Use UUID string to reliably identify the player
            ScanJob job = new ScanJob(player.getUuid().toString(), world.getRegistryKey().getValue().toString(), startPos, desiredCount);
            JOB_QUEUE.addLast(job);
            player.sendMessage(Text.literal("[DeathRoad] Scan enqueued. The server will process it in the background."), false);
            player.sendMessage(Text.literal("Use /deathroad scan to enqueue another or wait for results."), false);
            return 1;
        } catch (Exception e) {
            source.sendError(Text.literal("Scan enqueue failed: " + e.getMessage()));
            return 0;
        }
    }

    private static List<BlockPos> findVillageChain(ServerWorld world, BlockPos start, int count) {
        // Collect a wide set of candidate villages around the starting point, then greedily pick nearest unique ones.
        int maxSearchRadius = 20000; // same hard cap
        List<BlockPos> candidates = collectVillageCandidates(world, start, maxSearchRadius, count);

        if (candidates.isEmpty()) return new ArrayList<>();

        final int minUniqueDistance = 900; // enforce at least 900 blocks between unique villages
        final long minUniqueDistanceSq = (long) minUniqueDistance * minUniqueDistance;

        List<BlockPos> chain = new ArrayList<>();
        BlockPos current = start;

        while (chain.size() < count && !candidates.isEmpty()) {
            BlockPos best = null;
            long bestDistSq = Long.MAX_VALUE;
            for (BlockPos c : candidates) {
                long dx = (long) c.getX() - current.getX();
                long dz = (long) c.getZ() - current.getZ();
                long distSq = dx * dx + dz * dz;
                if (distSq < bestDistSq) {
                    bestDistSq = distSq;
                    best = c;
                }
            }
            if (best == null) break;

            // add best to chain
            chain.add(best);

            // remove best and any candidates too close to best (within minUniqueDistance)
            List<BlockPos> remaining = new ArrayList<>();
            for (BlockPos c : candidates) {
                long dx = (long) c.getX() - best.getX();
                long dz = (long) c.getZ() - best.getZ();
                if (dx * dx + dz * dz > minUniqueDistanceSq) remaining.add(c);
            }
            candidates = remaining;

            current = best;
        }

        return chain;
    }

    // Collect potential village positions within maxRadius of center using ring sampling.
    private static List<BlockPos> collectVillageCandidates(ServerWorld world, BlockPos centerPos, int maxRadius, int desiredCount) {
        List<BlockPos> found = new ArrayList<>();
        // Wider spacing between rings but smaller local search radius so each sampled center finds local villages
        final int ringStep = 1024; // distance between rings where we sample centers
        final int numDirections = 36; // number of directions per ring
        final int localSearchRadius = 256; // small local radius to avoid the same village being found from many centers
        final int minUniqueDistance = 900; // enforce at least 900 blocks between unique villages
        final long minUniqueDistanceSq = (long) minUniqueDistance * minUniqueDistance;

        // try a direct locate with a modest radius first
        try {
            BlockPos direct = world.locateStructure(StructureTags.VILLAGE, centerPos, Math.min(2000, maxRadius / 4), false);
            if (direct != null) found.add(direct);
        } catch (Throwable ignored) {
        }

        for (int r = ringStep; r <= maxRadius; r += ringStep) {
            for (int d = 0; d < numDirections; d++) {
                double angle = (2.0 * Math.PI * d) / numDirections;
                int cx = centerPos.getX() + (int) Math.round(r * Math.cos(angle));
                int cz = centerPos.getZ() + (int) Math.round(r * Math.sin(angle));
                BlockPos sampleCenter = new BlockPos(cx, centerPos.getY(), cz);
                try {
                    BlockPos foundPos = world.locateStructure(StructureTags.VILLAGE, sampleCenter, localSearchRadius, false);
                    if (foundPos == null) continue;

                    // ignore positions too close to the sample center (player inside)
                    long dxC = (long) sampleCenter.getX() - foundPos.getX();
                    long dzC = (long) sampleCenter.getZ() - foundPos.getZ();
                    if (dxC * dxC + dzC * dzC < 16 * 16) continue;

                    // deduplicate against already found by distance
                    boolean dup = false;
                    for (BlockPos e : found) {
                        long dx = (long) e.getX() - foundPos.getX();
                        long dz = (long) e.getZ() - foundPos.getZ();
                        if (dx * dx + dz * dz <= minUniqueDistanceSq) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        found.add(foundPos);
                        if (found.size() >= Math.max(8, desiredCount * 4)) return found; // stop early when we have enough
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        return found;
    }

    // Background scan job type
    private static class ScanJob {
        final String playerName;
        final String worldId;
        final BlockPos center;
        final int desiredCount;
        final List<BlockPos> found = new ArrayList<>();

        // sampling state
        int ring = 1024; // start ring distance
        int directionIndex = 0;
        final int ringStep = 1024;
        final int numDirections = 36;
        final int localSearchRadius = 256;
        final int maxRadius = 7000;

        ScanJob(String playerName, String worldId, BlockPos center, int desiredCount) {
            this.playerName = playerName;
            this.worldId = worldId;
            this.center = center;
            this.desiredCount = desiredCount;
        }

        boolean hasMoreWork() {
            return ring <= maxRadius;
        }

        void processNextSample(MinecraftServer server) {
            try {
                // find the target world by matching registry key string
                ServerWorld targetWorld = null;
                for (ServerWorld w : server.getWorlds()) {
                    if (w.getRegistryKey().getValue().toString().equals(this.worldId)) {
                        targetWorld = w;
                        break;
                    }
                }
                if (targetWorld == null) return;

                if (ring > maxRadius) return;

                double angle = (2.0 * Math.PI * directionIndex) / numDirections;
                int cx = center.getX() + (int) Math.round(ring * Math.cos(angle));
                int cz = center.getZ() + (int) Math.round(ring * Math.sin(angle));
                BlockPos sampleCenter = new BlockPos(cx, center.getY(), cz);

                try {
                    BlockPos foundPos = targetWorld.locateStructure(StructureTags.VILLAGE, sampleCenter, localSearchRadius, false);
                    if (foundPos != null) {
                        // dedupe
                        boolean dup = false;
                        for (BlockPos e : found) {
                            long dx = (long) e.getX() - foundPos.getX();
                            long dz = (long) e.getZ() - foundPos.getZ();
                            if (dx * dx + dz * dz <= 900L * 900L) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup) found.add(foundPos);
                    }
                } catch (Throwable ignored) {
                }

                // advance direction/ring
                directionIndex++;
                if (directionIndex >= numDirections) {
                    directionIndex = 0;
                    ring += ringStep;
                }
            } catch (Throwable t) {
                // swallow errors to avoid crashing the tick
            }
        }

        void finish(MinecraftServer server) {
            // find player and send results
            ServerPlayerEntity player = null;
            for (ServerWorld w : server.getWorlds()) {
                for (ServerPlayerEntity p : w.getPlayers()) {
                    if (p.getUuid().toString().equals(this.playerName)) {
                        player = p;
                        break;
                    }
                }
                if (player != null) break;
            }
            if (player == null) return; // player left

            player.sendMessage(Text.literal("[DeathRoad] Scan finished. Collected " + found.size() + " candidate villages."), false);
            int i = 1;
            for (BlockPos p : found) {
                player.sendMessage(Text.literal("candidate " + i + ": " + p.getX() + ", " + p.getY() + ", " + p.getZ()), false);
                i++;
                if (i > 200) break;
            }

            // Cache the results for quick access by /deathroad
            String cacheKey = player.getUuid().toString() + "|" + worldId;
            LATEST_SCAN_RESULTS.put(cacheKey, new ArrayList<>(found));
        }
    }

    // Build a greedy chain from a pre-collected set of candidate villages
    private static List<BlockPos> buildChainFromCandidates(List<BlockPos> candidates, BlockPos start, int count) {
        final int minUniqueDistance = 900;
        final long minUniqueDistanceSq = (long) minUniqueDistance * minUniqueDistance;

        List<BlockPos> remaining = new ArrayList<>(candidates);
        List<BlockPos> chain = new ArrayList<>();
        BlockPos current = start;

        while (chain.size() < count && !remaining.isEmpty()) {
            BlockPos best = null;
            long bestDistSq = Long.MAX_VALUE;
            for (BlockPos c : remaining) {
                long dx = (long) c.getX() - current.getX();
                long dz = (long) c.getZ() - current.getZ();
                long distSq = dx * dx + dz * dz;
                if (distSq < bestDistSq) {
                    bestDistSq = distSq;
                    best = c;
                }
            }
            if (best == null) break;

            // add best to chain
            chain.add(best);

            // remove best and any candidates too close to best (within minUniqueDistance)
            List<BlockPos> newRem = new ArrayList<>();
            for (BlockPos c : remaining) {
                long dx = (long) c.getX() - best.getX();
                long dz = (long) c.getZ() - best.getZ();
                if (dx * dx + dz * dz > minUniqueDistanceSq) {
                    newRem.add(c);
                }
            }
            remaining = newRem;

            current = best;
        }

        return chain;
    }

}
