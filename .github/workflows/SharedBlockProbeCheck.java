import org.zstack.storage.primary.sharedblock.SharedBlockLeaseReadiness;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class SharedBlockProbeCheck {
    public static void main(String[] args) {
        Set<String> clusters = Collections.singleton("fixture-cluster");
        Set<String> hosts = new HashSet<>(Arrays.asList("local-fixture", "peer-fixture"));
        Map<String, Long> reports = new HashMap<>();
        reports.put("local-fixture", 60L);
        if (!args[0].isEmpty()) {
            reports.put("peer-fixture", Long.valueOf(args[0]));
        }

        SharedBlockLeaseReadiness.Result actual = SharedBlockLeaseReadiness.evaluateSnapshot(
                clusters, hosts, clusters, hosts, 60L, 60L, reports);
        SharedBlockLeaseReadiness.Result expected = SharedBlockLeaseReadiness.Result.valueOf(args[1]);
        if (actual != expected) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }
}
