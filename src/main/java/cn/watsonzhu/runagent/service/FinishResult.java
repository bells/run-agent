package cn.watsonzhu.runagent.service;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.model.running.DistanceType;

/** Values parsed from one user turn. Never treat goal times, paces or starting clocks as elapsed time. */
record FinishResult(double meters, String project, int net, int gun, int elapsed, int target, boolean conflict) {
    private static final Pattern DISTANCE = Pattern.compile(
            "半程马拉松|半马|全程马拉松|全马|(?<![\\d.])(\\d{1,3}(?:\\.\\d{1,4})?)\\s*(?:公里|千米|km|k(?![a-z]))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TIME = Pattern.compile("(?<![\\d.])(?<!\\d:)(?:(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?![:\\d])"
            + "|(\\d{1,2})\\s*(?:小时|钟头|时)(?:\\s*(\\d{1,2})\\s*分(?:钟)?(?:\\s*(\\d{1,2})\\s*秒)?)?"
            + "|(\\d{1,3})\\s*分(?:钟)?(?:\\s*(\\d{1,2})\\s*秒)?)(?!半|[钟秒])");
    private static final Pattern GOAL = Pattern.compile("(?:目标|计划|预计|估计|希望|争取|想跑|冲击|挑战|跑进|破|差距|离|提高到|提到|能否跑到|如果).{0,8}$");
    private static final Pattern CLOCK = Pattern.compile("发枪|开跑|起跑|出发|早上|上午|下午|晚上|凌晨|今天早|明早|配速|每公里|每千米");
    private static final Pattern NET = Pattern.compile("净(?:计时|成绩|时间|用时|时)|芯片(?:时间|成绩)");
    private static final Pattern GUN = Pattern.compile("枪声(?:成绩|时间|计时|用时)?");
    private static final Pattern LABEL = Pattern.compile("净成绩|净计时|净时间|净用时|枪声成绩|枪声时间|完赛成绩|完赛用时|芯片成绩");
    private static final Pattern SHORT_GOAL = Pattern.compile("(?:跑进|目标|离|冲击|破)\\s*([1-5])([0-5]\\d)(?!\\d|分)");
    private static final Pattern START_OR_PACE = Pattern.compile("^\\s*(?:发枪|开跑|起跑|出发|/|每公里|配速|点)");
    private static final Pattern INTENT = Pattern.compile("成绩|用时|跑了|完赛|跑完|水平|怎么样|快吗|慢吗|耗时|计时|跑得|破二|破2");

    static String normalize(String raw) {
        return Normalizer.normalize(raw, Normalizer.Form.NFKC).strip();
    }

    static FinishResult parse(String raw) {
        String text = normalize(raw);
        var distances = new LinkedHashSet<Double>();
        String project = "";
        var distance = DISTANCE.matcher(text);
        while (distance.find()) {
            if (distance.start() > 0 && text.charAt(distance.start() - 1) == '每') continue;
            double meters = distance.group(1) != null ? Double.parseDouble(distance.group(1)) * 1000
                    : distance.group().startsWith("半") ? DistanceType.HALF_MARATHON.meters() : DistanceType.MARATHON.meters();
            if (meters <= 0) continue;
            if (distances.add(meters)) project = distance.group().replaceAll("\\s", "");
        }
        double meters = distances.isEmpty() ? 0 : distances.getFirst();
        var net = new LinkedHashSet<Integer>();
        var gun = new LinkedHashSet<Integer>();
        var other = new LinkedHashSet<Integer>();
        var goals = new LinkedHashSet<Integer>();
        boolean invalid = false;
        var time = TIME.matcher(text);
        boolean explicit = INTENT.matcher(text).find();
        int last = 0;
        while (time.find()) {
            String before = text.substring(Math.max(last, time.start() - 24), time.start()).replaceFirst("(?s)^.*[,。!?;\\n]", "");
            last = time.end();
            String after = text.substring(time.end(), Math.min(text.length(), time.end() + 10));
            if (START_OR_PACE.matcher(after).find() || CLOCK.matcher(before).find()
                    && !LABEL.matcher(before).find() && !before.matches(".*(?:跑完|用时|跑了|完赛).*")) continue;
            boolean goal = GOAL.matcher(before).find();
            int seconds = seconds(time, meters, goal || explicit && meters > 0);
            if (seconds <= 0) {
                invalid = true;
                continue;
            }
            if (goal) goals.add(seconds);
            else if (NET.matcher(before).find()) net.add(seconds);
            else if (GUN.matcher(before).find()) gun.add(seconds);
            else other.add(seconds);
        }
        var shortGoal = SHORT_GOAL.matcher(text);
        while (shortGoal.find()) goals.add(number(shortGoal, 1) * 3600 + number(shortGoal, 2) * 60);
        boolean conflict = invalid || goals.size() > 1 || distances.size() > 1 || net.size() > 1 || gun.size() > 1 || other.size() > 1
                || !other.isEmpty() && (!net.isEmpty() || !gun.isEmpty())
                || !net.isEmpty() && !gun.isEmpty() && net.getFirst() > gun.getFirst();
        return new FinishResult(meters, project, one(net), one(gun), one(other), one(goals), conflict);
    }

    private static int seconds(Matcher m, double meters, boolean explicit) {
        int h, min, sec;
        if (m.group(1) != null) {
            h = number(m, 1);
            min = number(m, 2);
            sec = number(m, 3);
            if (m.group(3) == null) {
                if ((meters >= 20000 || meters == 0) && h > 0 && h <= 9 && explicit) sec = 0;
                else if (meters > 0 && meters <= 10000 && h >= 10 && explicit) return min < 60 ? h * 60 + min : 0;
                else return 0;
            }
        } else if (m.group(4) != null) {
            h = number(m, 4);
            min = number(m, 5);
            sec = number(m, 6);
        } else {
            int totalMinutes = number(m, 7);
            h = totalMinutes / 60;
            min = totalMinutes % 60;
            sec = number(m, 8);
        }
        return h >= 24 || min >= 60 || sec >= 60 ? 0 : h * 3600 + min * 60 + sec;
    }

    private static int number(Matcher m, int group) {
        return m.group(group) == null ? 0 : Integer.parseInt(m.group(group));
    }

    private static int one(Set<Integer> values) {
        return values.size() == 1 ? values.iterator().next() : 0;
    }

    boolean hasTime() { return net > 0 || gun > 0 || elapsed > 0; }

    FinishResult withHistory(FinishResult prior) {
        boolean current = hasTime();
        return new FinishResult(meters > 0 ? meters : prior.meters, meters > 0 ? project : prior.project,
                current ? net : prior.net, current ? gun : prior.gun, current ? elapsed : prior.elapsed,
                target, conflict || !current && prior.conflict);
    }

    /** Rebuild a notice from bounded typed values. Never copy a sender, recipient, bib or URL. */
    String summary() {
        if (conflict) return "完赛通知（计时或项目有歧义）";
        return "完赛通知 " + project + (net > 0 ? " 净成绩 " + clock(net) : "")
                + (gun > 0 ? " 枪声成绩 " + clock(gun) : "") + (elapsed > 0 ? " 用时 " + clock(elapsed) : "")
                + (target > 0 ? " 目标 " + clock(target) : "");
    }

    static String clock(int seconds) {
        return "%02d:%02d:%02d".formatted(seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    static String duration(long seconds) {
        return (seconds >= 3600 ? seconds / 3600 + "小时" : "")
                + (seconds % 3600 >= 60 ? seconds / 60 % 60 + "分" : "")
                + (seconds % 60 != 0 || seconds == 0 ? seconds % 60 + "秒" : "");
    }
}
