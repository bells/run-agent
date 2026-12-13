package cn.watsonzhu.runagent.marathon;

import java.util.ArrayList;
import java.util.List;

import static cn.watsonzhu.runagent.marathon.MarathonData.*;

/** The DOMESTIC board in existing snapshots specifically denotes a verified Chinese ranking. */
record PodiumSelection(Category category, RaceCountry country) {
    static final PodiumSelection ALL = new PodiumSelection(null, null);

    List<Group> groups(Podium podium) {
        if (podium == null) return List.of();
        var selected = new ArrayList<Group>();
        for (var group : podium.groups()) {
            if (category != null && category != group.category()) continue;
            if (country == null) {
                selected.add(new Group(group.category(), group.subCategory(), group.source(), group.results(), group.withdrawals()));
            } else if (group.subCategory() == SubCategory.DOMESTIC) {
                if (country.equals(RaceCountry.CHINA)) selected.add(group);
            } else if (!hasChineseBoard(podium, group.category())) {
                var ranks = group.results().stream().filter(row -> country.matches(row.nationality())).limit(3).toList();
                var others = group.otherFinishers().stream().filter(row -> country.matches(row.nationality()))
                        .limit(3 - ranks.size()).toList();
                if (!ranks.isEmpty() || !others.isEmpty()) {
                    selected.add(new Group(group.category(), SubCategory.OVERALL, group.source(), ranks, List.of(), others));
                }
            }
        }
        return selected;
    }

    private boolean hasChineseBoard(Podium podium, Category sex) {
        return country.equals(RaceCountry.CHINA) && podium.groups().stream()
                .anyMatch(group -> group.category() == sex && group.subCategory() == SubCategory.DOMESTIC);
    }

    boolean complete(List<Group> groups) {
        var board = country == null ? SubCategory.OVERALL : SubCategory.DOMESTIC;
        return groups.stream().filter(group -> group.subCategory() == board
                && group.results().stream().map(Rank::rank).distinct().count() == 3)
                .count() == (category == null ? 2 : 1);
    }
}
