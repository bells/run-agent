package cn.watsonzhu.runagent.review;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Contiguous blocks of complete kilometres. Never interpolate a GPS jump into a race result. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RunReviewPacing(List<Section> sections, Integer suspectKm, String caution, boolean reanalyzed) {
    public record Section(int fromKm, int toKm, long startSecond, long endSecond,
                          int paceSecondsPerKm, int fastest, int slowest) {
        String label() {
            return (fromKm == toKm ? "第 " + fromKm : "第 " + fromKm + "–" + toKm) + " 公里";
        }
    }

    public RunReviewPacing {
        sections = List.copyOf(sections);
    }

    RunReviewPacing asReanalysis() {
        return new RunReviewPacing(sections, suspectKm, caution, true);
    }

    static RunReviewPacing analyze(List<RunReviewEvidence.Split> splits) {
        int n = splits.size() - (splits.getLast().partial() ? 1 : 0);
        if (n < 5) return null;
        int[] paces = new int[n];
        long[] times = new long[n + 1];
        double[] meters = new double[n + 1];
        for (int i = 0; i < n; i++) {
            var part = splits.get(i);
            long pace = Math.round(1000.0 * part.movingSeconds() / part.distanceMeters());
            if (pace < 1 || pace > 86400) return null;
            paces[i] = (int) pace;
            times[i + 1] = times[i] + part.movingSeconds();
            meters[i + 1] = meters[i] + part.distanceMeters();
        }
        int suspect = isolatedJump(paces);
        String caution = suspect < 0 ? null :
                "第 %d 公里记录为 %s/km，相邻两公里为 %s/km 和 %s/km。疑似 GPS 漂移或计距异常，已排除该公里。全程距离和均配保留设备读数，不能据此推算正式成绩。"
                        .formatted(suspect + 1, pace(paces[suspect]), pace(paces[suspect - 1]), pace(paces[suspect + 1]));
        List<Section> sections = new ArrayList<>();
        // Prefer comparing continuous kilometres on the same side of the jump.
        int start = suspect + 1;
        int pivot = sustainedChange(paces, start);
        if (suspect >= 0) sections.add(section(0, suspect, paces, times, meters));
        if (pivot < 0 && (suspect < 0 || n - start >= 6)) pivot = (n + start) / 2;
        if (pivot > start) {
            sections.add(section(start, pivot, paces, times, meters));
            start = pivot;
        }
        sections.add(section(start, n, paces, times, meters));
        return new RunReviewPacing(sections, suspect < 0 ? null : suspect + 1, caution, false);
    }

    private static int isolatedJump(int[] paces) {
        int median = Arrays.stream(paces).sorted().toArray()[paces.length / 2];
        int candidate = -1;
        for (int i = 0; i < paces.length; i++) {
            // Require both an extreme absolute pace and a large relative jump.
            // Repeated fast reps and gradual changes are not isolated sensor errors.
            if (paces[i] > 180 || paces[i] > median * 0.65 || median - paces[i] < 90) continue;
            if (candidate != -1) return -1;
            candidate = i;
        }
        if (candidate <= 0 || candidate == paces.length - 1) return -1;
        int left = paces[candidate - 1], right = paces[candidate + 1];
        return Math.abs(left - right) <= median * 0.15
                && paces[candidate] <= Math.min(left, right) * 0.65 ? candidate : -1;
    }

    private static int sustainedChange(int[] paces, int from) {
        // Compare against a recent median. A single slow kilometre or a short finish is insufficient.
        for (int i = from + 3; i <= paces.length - 3; i++) {
            int[] previous = Arrays.copyOfRange(paces, Math.max(from, i - 5), i);
            Arrays.sort(previous);
            int baseline = previous[previous.length / 2];
            double margin = Math.max(15, baseline * 0.06);
            int direction = Integer.compare(paces[i], baseline);
            int sustained = 0;
            for (int j = i; j < paces.length; j++) {
                if (direction * (paces[j] - baseline) >= margin) sustained++;
                else if (j < i + 3) break;
            }
            if (sustained >= 3 && sustained >= (paces.length - i) * 0.75) return i;
        }
        return -1;
    }

    private static Section section(int from, int end, int[] paces, long[] times, double[] meters) {
        var stats = Arrays.stream(paces, from, end).summaryStatistics();
        int average = (int) Math.round(1000.0 * (times[end] - times[from]) / (meters[end] - meters[from]));
        return new Section(from + 1, end, times[from], times[end], average, stats.getMin(), stats.getMax());
    }

    private static String pace(int seconds) {
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private Section reference() {
        return sections.get(sections.size() - 2);
    }

    private int delta() {
        return sections.getLast().paceSecondsPerKm() - reference().paceSecondsPerKm();
    }

    List<String> observations() {
        Section ref = reference(), last = sections.getLast();
        int spread = ref.slowest() - ref.fastest();
        String opening = ref.label() + "平均 " + pace(ref.paceSecondsPerKm()) + "/km。";
        if (ref.toKm() > ref.fromKm()) {
            opening += spread <= 15 ? "这段最快和最慢只差 %d 秒，节奏很稳。".formatted(spread)
                    : "单公里配速在 %s 至 %s 之间。".formatted(pace(ref.fastest()), pace(ref.slowest()));
        }
        int gap = Math.abs(delta());
        boolean consistent = delta() > 0 ? last.fastest() > ref.slowest() : last.slowest() < ref.fastest();
        String change = gap <= 5 ? "两段均配相差 %d 秒/公里。".formatted(gap)
                : "比上一段每公里%s %d 秒。".formatted(delta() > 0 ? "慢" : "快", gap);
        if (gap > 5 && !consistent && last.slowest() - last.fastest() >= 45) {
            change += "这一段内最快和最慢相差 %d 秒，均值不能代表每一公里。".formatted(last.slowest() - last.fastest());
        }
        if (consistent && gap > 5 && last.toKm() - last.fromKm() >= 2 && last.fromKm() == ref.toKm() + 1) {
            change += "从第 %d 公里起，连续 %d 公里都比上一段%s。".formatted(last.fromKm(),
                    last.toKm() - last.fromKm() + 1, delta() > 0 ? "慢" : "快");
        }
        return List.of(opening, last.label() + "平均 " + pace(last.paceSecondsPerKm()) + "/km，" + change);
    }

    String focus() {
        var last = sections.getLast();
        if (last.slowest() - last.fastest() >= 60 && reference().slowest() - reference().fastest() >= 60) {
            return "两段内部的速度变化都较大。如果是间歇训练，单独比较每组快段的用时和恢复感受，别把慢段算成后程失速。";
        }
        if (delta() > 5) {
            return "下次跑相近距离时，提前在第 %d 公里附近检查呼吸和动作。若体感变吃力，先放松肩膀、把呼吸稳下来，别为追回表上的均配突然加速。"
                    .formatted(Math.max(1, last.fromKm() - 1));
        }
        if (delta() < -5) return "后段更快。回想提速时呼吸是否仍可控，区分主动加速与前段被迫放慢，下一次只在动作仍放松时提速。";
        return "两段平均配速接近。下次在相同路段对照呼吸和步频，看看维持同一节奏是否需要更大努力。";
    }

    String coachingFocus() {
        String focus = delta() > 5 ? "后段均配较慢，建议写明如何按体感控制前段并在中途复查呼吸，不能推断体能不足。"
                : delta() < -5 ? "后段均配较快，建议关注自然提速时能否维持放松动作。" : "建议关注相近配速下的体感变化。";
        return suspectKm == null ? focus
                : focus + "计距存在孤立异常，禁止将均配作为训练目标或解释为冲刺。建议按体感恢复，用路标手动计圈核对。";
    }

    String practice() {
        String recovery = "下一次先按能完整说句子的强度轻松跑，双腿仍沉就改为走跑交替。";
        if (suspectKm != null) return recovery + "遇到手表突然报快，先稳住体感，用连续两个路标的手动计圈核对配速。";
        return recovery + "在中途和结束前各记录一次体感，跑后对照这两段的配速差。";
    }
}
