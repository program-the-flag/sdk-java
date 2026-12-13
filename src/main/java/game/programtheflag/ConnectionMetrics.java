package game.programtheflag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

final class ConnectionMetrics {
    private static final int CAPACITY = 160;
    private static final long REPORT_INTERVAL = TimeUnit.SECONDS.toNanos(2);
    private static final long MAX_INPUT_AGE = TimeUnit.SECONDS.toNanos(10);

    private final LinkedHashMap<Long, Long> pending = new LinkedHashMap<>();
    private final ArrayList<Integer> ackMs = new ArrayList<>();
    private final ArrayList<Integer> stateGapMs = new ArrayList<>();
    private Long previousSnapshot;
    private boolean scoreBreak;
    private long reportAt = System.nanoTime() + REPORT_INTERVAL;

    private static int milliseconds(long nanos) {
        return (int) Math.min(65_535, (nanos + 500_000) / 1_000_000);
    }

    synchronized void sent(long sequence, long now) {
        pending.put(sequence, now);
        if (pending.size() > 640) {
            var oldest = pending.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }

    synchronized void ack(long sequence, long now, boolean accepted) {
        var sent = pending.remove(sequence);
        if (accepted && sent != null && now - sent <= MAX_INPUT_AGE && ackMs.size() < CAPACITY) {
            ackMs.add(milliseconds(now - sent));
        }
    }

    synchronized void snapshot(boolean running, long now) {
        if (!running || scoreBreak) {
            resetSnapshot();
            return;
        }
        if (previousSnapshot != null && stateGapMs.size() < CAPACITY) {
            stateGapMs.add(milliseconds(now - previousSnapshot));
        }
        previousSnapshot = now;
    }

    synchronized void resetSnapshot() { previousSnapshot = null; }

    synchronized void countdown(boolean active) {
        scoreBreak = active;
        resetSnapshot();
    }

    synchronized ObjectNode takeReport(ObjectMapper mapper, long now) {
        if (now - reportAt < 0) return null;
        reportAt = now + REPORT_INTERVAL;
        if (ackMs.isEmpty() && stateGapMs.isEmpty()) return null;
        var report = mapper.createObjectNode();
        report.set("ackMs", mapper.valueToTree(ackMs));
        report.set("stateGapMs", mapper.valueToTree(stateGapMs));
        ackMs.clear();
        stateGapMs.clear();
        return report;
    }
}
