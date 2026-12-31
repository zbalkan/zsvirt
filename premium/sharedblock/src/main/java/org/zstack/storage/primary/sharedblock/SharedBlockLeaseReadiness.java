package org.zstack.storage.primary.sharedblock;

import java.util.Map;
import java.util.Set;

/** Evaluates reported settings for a complete storage topology snapshot. */
public final class SharedBlockLeaseReadiness {
    public enum Result {
        READY, UNKNOWN_CONFIGURATION, INVALID_TIMEOUT, MIXED_CLUSTER_TIMEOUT, TOPOLOGY_CHANGED,
        INSUFFICIENT_TIMEOUT, UNKNOWN_RUNTIME, RUNTIME_MISMATCH
    }

    private SharedBlockLeaseReadiness() {
    }

    public static Result evaluateSnapshot(Set<String> clusters, Set<String> hosts,
                                          Set<String> currentClusters, Set<String> currentHosts,
                                          Long expected, Long currentExpected, Map<String, Long> running) {
        if (clusters == null || hosts == null || !clusters.equals(currentClusters)
                || !hosts.equals(currentHosts) || expected == null || !expected.equals(currentExpected)) {
            return Result.TOPOLOGY_CHANGED;
        }
        Map<String, Long> configured = new java.util.HashMap<>();
        for (String cluster : clusters) {
            configured.put(cluster, expected);
        }
        return evaluate(clusters, configured, hosts, running, false);
    }

    public static Result evaluate(Set<String> attachedClusters, Map<String, Long> configuredTimeouts,
                                  Set<String> connectedHosts, Map<String, Long> runningTimeouts,
                                  boolean blockVolumesOnLoss) {
        if (attachedClusters == null || attachedClusters.isEmpty() || configuredTimeouts == null) {
            return Result.UNKNOWN_CONFIGURATION;
        }

        Long requested = null;
        for (String cluster : attachedClusters) {
            Long configured = configuredTimeouts.get(cluster);
            if (configured == null) {
                return Result.UNKNOWN_CONFIGURATION;
            }
            if (configured < 1 || configured > 300) {
                return Result.INVALID_TIMEOUT;
            }
            if (requested == null) {
                requested = configured;
            } else if (!requested.equals(configured)) {
                return Result.MIXED_CLUSTER_TIMEOUT;
            }
        }

        if (blockVolumesOnLoss && requested < 30) {
            return Result.INSUFFICIENT_TIMEOUT;
        }
        if (connectedHosts == null || connectedHosts.isEmpty() || runningTimeouts == null) {
            return Result.UNKNOWN_RUNTIME;
        }

        for (String host : connectedHosts) {
            Long running = runningTimeouts.get(host);
            if (running == null || running < 1) {
                return Result.UNKNOWN_RUNTIME;
            }
            if (!requested.equals(running)) {
                return Result.RUNTIME_MISMATCH;
            }
        }

        return Result.READY;
    }
}
