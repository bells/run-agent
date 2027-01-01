package cn.watsonzhu.runagent.marathon;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.marathon.RacePlacings.Division;
import cn.watsonzhu.runagent.marathon.RacePlacings.Slot;

/** The model can propose a binding within one numbered sentence, never a new source or a rank. */
final class RaceReportExtraction {
    record Candidate(int report, Slot slot, String sentence, String clock) {}
    record Finding(Integer sentence, String runner, Integer rank, String time) {}
    record Extraction(List<Finding> findings) {}

    private static final Pattern RANK = Pattern.compile(RacePlacings.RANK);
    private static final Pattern AMBIGUOUS = Pattern.compile(
            "未|不曾|没|否认|并非|疑似|或将|若|如果|有望|目标|能否|挑战|曾经|往年|历届|分别|并列|接力|团队|闺蜜|亲子|公里组|[?]|、|[和与及跟]另|陪跑|领跑员|教练|第[0-9]{2,}名|击败|力压|落后|领先");
    private final List<Candidate> options = new ArrayList<>();

    void offer(int report, String group, String sentence) {
        if (options.size() >= 24 || sentence.length() > 180 || AMBIGUOUS.matcher(sentence).find()) return;
        var time = RaceReport.TIME.matcher(sentence);
        var rank = RANK.matcher(sentence);
        if (!time.find() || !rank.find()) return;
        var slot = new Slot(group, Division.OVERALL, RacePlacings.place(rank.group()));
        String clock = time.group();
        if (time.find() || rank.find()) return;
        options.add(new Candidate(report, slot, sentence, clock));
    }

    void supplement(List<RaceReport.Report> reports, RaceReport.Budget budget, RaceReportAudit audit) {
        if (options.isEmpty() || budget.client() == null) return;
        Set<Slot> filled = new HashSet<>();
        reports.forEach(report -> report.rows().forEach(row -> filled.add(row.slot())));
        var candidates = options.stream().filter(c -> !filled.contains(c.slot())).limit(6).toList();
        if (candidates.isEmpty()) return;
        var timeout = budget.remaining(4000);
        if (timeout.isZero()) {
            audit.model = "NO_BUDGET";
            return;
        }
        var input = new StringBuilder();
        for (int i = 0; i < candidates.size(); i++) {
            var c = candidates.get(i);
            input.append(i).append(" | ").append(c.slot().group()).append(" | ").append(c.sentence()).append('\n');
        }
        var extracted = budget.client().extractPlacings(input.toString(), timeout, audit);
        if (extracted == null || extracted.findings() == null || extracted.findings().size() > candidates.size()) {
            if (extracted != null) audit.model = "INVALID";
            return;
        }
        for (var finding : extracted.findings()) {
            audit.rejectedRows++;
            if (finding == null || finding.sentence() == null || finding.sentence() < 0
                    || finding.sentence() >= candidates.size()) continue;
            var c = candidates.get(finding.sentence());
            if (filled.contains(c.slot()) || finding.rank() == null || finding.rank() != c.slot().place().ordinal() + 1
                    || !c.clock().equals(finding.time()) || !attributable(c.sentence(), finding.runner())) continue;
            String timing = c.sentence().contains("净成绩") ? "（净成绩）"
                    : c.sentence().contains("枪声成绩") ? "（枪声成绩）" : "";
            var row = RacePlacings.checked(c.slot(), finding.runner(), null, c.clock(), null, timing);
            if (row == null || !row.name().equals(finding.runner())) continue;
            reports.get(c.report()).rows().add(row);
            filled.add(c.slot());
            audit.rejectedRows--;
            audit.modelRows++;
        }
    }

    private static boolean attributable(String sentence, String runner) {
        if (runner == null || !runner.matches("[\\p{IsHan}]{2,5}") || sentence.indexOf(runner) != sentence.lastIndexOf(runner)) return false;
        // Anchor both ends of the name. A substring of a coach, team or longer runner name is not evidence.
        return Pattern.compile("(?:^|[, :]|选手|运动员|跑者|[男女]子组|来自[\\p{IsHan}]{2,8}的|(?:冠军|亚军|季军|第[一二三123]名?)(?:由|是|为))"
                + Pattern.quote(runner) + "(?:凭借|凭|用时|以|摘得|夺得|夺冠|斩获|拿下|获得|收获|位列|冲线|摘下|跑出|问鼎|折桂)")
                .matcher(sentence).find();
    }
}
