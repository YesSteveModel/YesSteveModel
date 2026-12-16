package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class PhysicsCollisionGroups {
    static final int GROUP_COUNT = 16;
    private static final int POLICY_COUNT = 8;

    record Assignment(int group, int mask) {
    }

    record Policy(int group, boolean body, boolean within, boolean between) {
        private int type() {
            return (body ? 1 : 0) | (within ? 2 : 0) | (between ? 4 : 0);
        }

        private boolean usesNonCollisionSet() {
            return !within && between;
        }

        private boolean needsDistinctGroup() {
            return within && !between;
        }
    }

    private final List<Policy> policies;
    private final int[] policyCounts;
    private final int[] groups;
    private final int[] masks;
    private final int[] clearMasks;
    private final int[] betweenCounts = new int[GROUP_COUNT];
    private final int[] colliderAccess = new int[GROUP_COUNT];
    private final int[] equivalentGroups = new int[GROUP_COUNT];
    private final int[] groupOrder = new int[GROUP_COUNT];
    private final int[] nextRank = new int[POLICY_COUNT];
    private final int[] remainingExclusive = new int[POLICY_COUNT];

    private PhysicsCollisionGroups(List<Policy> policies, List<Integer> counts) {
        this.policies = policies;
        policyCounts = counts.stream().mapToInt(Integer::intValue).toArray();
        groups = new int[policies.size()];
        masks = new int[groups.length];
        clearMasks = new int[groups.length];
    }

    static List<Assignment> solve(List<Policy> chains, List<PhysicsRigidBodyProto> advanced,
        List<PhysicsRigidBodyProto> colliders) throws IOException {
        if (chains.isEmpty())
            return List.of();

        var policies = new ArrayList<Policy>();
        var counts = new ArrayList<Integer>();
        var representative = new int[chains.size()];
        var shared = new int[GROUP_COUNT + 1][POLICY_COUNT];
        for (var row : shared)
            Arrays.fill(row, -1);
        int distinct = 0;
        for (int index = 0; index < chains.size(); ++index) {
            var chain = chains.get(index);
            var sameGroup = shared[chain.group() + 1];
            int type = chain.type();
            if (chain.needsDistinctGroup()) {
                // Chains that collide within themselves but not across chains require distinct groups.
                if (++distinct > GROUP_COUNT)
                    throw conflict();
                representative[index] = policies.size();
                policies.add(chain);
                counts.add(1);
            } else {
                // Extra per-chain vetoes are applied after solving. Only the base policy determines whether
                // chains can share a group, and non_collision_set can still distinguish roots within that group.
                if (sameGroup[type] < 0) {
                    sameGroup[type] = policies.size();
                    policies.add(chain);
                    counts.add(1);
                } else {
                    int existing = sameGroup[type];
                    counts.set(existing, counts.get(existing) + 1);
                }
                representative[index] = sameGroup[type];
            }
        }

        var solver = new PhysicsCollisionGroups(policies, counts);
        int occupied = solver.initialize(advanced, colliders);
        if (!solver.synthesizeMasks() || !solver.assign(0, occupied))
            throw conflict();

        var result = new ArrayList<Assignment>(chains.size());
        for (int index : representative) {
            result.add(new Assignment(solver.groups[index], solver.masks[index]));
        }
        return result;
    }

    private int initialize(List<PhysicsRigidBodyProto> advanced, List<PhysicsRigidBodyProto> colliders) {
        int occupied = 0;
        for (int index = 0; index < groups.length; ++index) {
            var policy = policies.get(index);
            int group = groups[index] = policy.group();
            if (group >= 0)
                occupied |= 1 << group;
            else if (policy.needsDistinctGroup())
                ++remainingExclusive[policy.type()];
        }
        for (var body : advanced) {
            int group = body.collisionGroup().orElseThrow();
            if (group >= 0 && group < GROUP_COUNT)
                occupied |= 1 << group;
        }
        for (var collider : colliders) {
            int groupBit = 1 << collider.collisionGroup().orElseThrow();
            int mask = collider.nonCollisionMask().orElseThrow();
            occupied |= groupBit;
            for (int group = 0; group < GROUP_COUNT; ++group) {
                if ((mask & (1 << group)) == 0)
                    colliderAccess[group] |= groupBit;
            }
        }
        for (int group = 0; group < GROUP_COUNT; ++group) {
            for (int other = group + 1; other < GROUP_COUNT; ++other) {
                int pair = (1 << group) | (1 << other);
                if ((occupied & pair) == 0 && sameMaskColumn(advanced, pair) && sameMaskColumn(colliders, pair)) {
                    equivalentGroups[group] |= 1 << other;
                    equivalentGroups[other] |= 1 << group;
                }
            }
        }
        int cursor = 0;
        for (int pass = 0; pass < 2; ++pass) {
            for (int rank = 0; rank < GROUP_COUNT; ++rank) {
                int group = (rank + 1) % GROUP_COUNT;
                boolean isOccupied = (occupied & (1 << group)) != 0;
                if (isOccupied == (pass == 1)) {
                    groupOrder[cursor++] = group;
                }
            }
        }
        return occupied;
    }

    private static boolean sameMaskColumn(List<PhysicsRigidBodyProto> bodies, int pair) {
        for (var body : bodies) {
            int bits = body.nonCollisionMask().orElseThrow() & pair;
            if (bits != 0 && bits != pair)
                return false;
        }
        return true;
    }

    private boolean assign(int index, int occupied) {
        while (index < groups.length && groups[index] >= 0)
            ++index;
        if (index == groups.length)
            return true;

        var policy = policies.get(index);
        int type = policy.type();
        boolean exclusive = policy.needsDistinctGroup();
        int minimum = nextRank[type];
        if (exclusive)
            --remainingExclusive[type];
        int end = exclusive ? GROUP_COUNT - remainingExclusive[type] : GROUP_COUNT;
        int seen = 0;
        for (int rank = minimum; rank < end; ++rank) {
            // Try unoccupied groups first (preferring 1..15, then 0) before reusing occupied groups.
            int group = groupOrder[rank];
            int bit = 1 << group;
            if ((seen & bit) != 0)
                continue;
            if ((occupied & bit) == 0) {
                seen |= interchangeableGroups(group, rank) & ~occupied;
            }

            groups[index] = group;
            // Permuting automatic chains with identical policies cannot change feasibility.
            if (exclusive)
                nextRank[type] = rank + 1;
            if (synthesizeMasks() && assign(index + 1, occupied | bit))
                return true;
            nextRank[type] = minimum;
        }
        groups[index] = -1;
        if (exclusive)
            ++remainingExclusive[type];
        return false;
    }

    private int interchangeableGroups(int group, int rank) {
        int equivalent = equivalentGroups[group];
        // A previous chain may have removed one of two equivalent labels from a policy's remaining domain.
        for (int minimum : nextRank) {
            if (minimum <= rank || minimum == GROUP_COUNT)
                continue;
            for (int higher = minimum; higher < GROUP_COUNT; ++higher) {
                equivalent &= ~(1 << groupOrder[higher]);
            }
        }
        return equivalent;
    }

    private boolean synthesizeMasks() {
        Arrays.fill(betweenCounts, 0);
        int betweenGroups = 0;
        for (int index = 0; index < groups.length; ++index) {
            int group = groups[index];
            if (group >= 0 && policies.get(index).between()) {
                betweenCounts[group] += policyCounts[index];
                betweenGroups |= 1 << group;
            }
        }
        for (int index = 0; index < groups.length; ++index) {
            int group = groups[index];
            if (group < 0)
                continue;

            var policy = policies.get(index);
            int own = 1 << group;
            // A collider's fixed mask can veto contact even when the chain enables body collisions.
            int clear = policy.body() ? colliderAccess[group] : 0;
            int mask = policy.body() ? 0 : colliderAccess[group];
            if (policy.within()) {
                clear |= own;
            } else if (!policy.usesNonCollisionSet()) {
                mask |= own;
            }
            if (policy.between()) {
                clear |= betweenCounts[group] == 1 ? betweenGroups & ~own : betweenGroups;
            }
            if ((clear & mask) != 0)
                return false;
            clearMasks[index] = clear;
            masks[index] = mask;
        }
        for (int a = 0; a < groups.length; ++a) {
            if (groups[a] < 0)
                continue;
            for (int b = a + 1; b < groups.length; ++b) {
                if (groups[b] < 0 || policies.get(a).between() && policies.get(b).between())
                    continue;

                int bitA = 1 << groups[a];
                int bitB = 1 << groups[b];
                if ((masks[a] & bitB) != 0 || (masks[b] & bitA) != 0)
                    continue;
                // One clear bit cannot be set if an allowed pair needs it. The other side can still veto.
                if (!policies.get(a).between() && (clearMasks[a] & bitB) == 0)
                    masks[a] |= bitB;
                else if ((clearMasks[b] & bitA) == 0)
                    masks[b] |= bitA;
                else if ((clearMasks[a] & bitB) == 0)
                    masks[a] |= bitB;
                else
                    return false;
            }
        }
        return true;
    }

    private static IOException conflict() {
        return new IOException(
            "physics.chains: collision policies cannot be represented by the 16 collision groups and masks");
    }
}
