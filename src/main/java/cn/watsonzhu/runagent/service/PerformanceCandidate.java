package cn.watsonzhu.runagent.service;

import java.util.List;

import cn.watsonzhu.runagent.service.AdviceCandidate.Person;
import cn.watsonzhu.runagent.service.AdviceCandidate.Relation;
import cn.watsonzhu.runagent.service.AdviceCandidate.TextRef;

/** Untrusted excerpts. Times, distance, lookup permissions and derived numbers belong to the host. */
public record PerformanceCandidate(Relation relation, Person subject, TextRef question, TextRef distance,
                                   TextRef net, TextRef gun, TextRef elapsed, Comparison comparison,
                                   TextRef comparisonRef, TextRef target, TextRef trainingRequest,
                                   TextRef standingsRequest) {
    public enum Comparison {
        GENERAL_POPULATION, RECREATIONAL_RUNNERS, SAME_RACE, AGE_GROUP, SELF, UNSPECIFIED
    }

    boolean continues() {
        return relation == Relation.CONTINUE || relation == Relation.CORRECT;
    }

    // A verbatim excerpt alone doesn't make a target a finish, nor a gun time a chip time.
    boolean grounded(List<String> turns) {
        for (var ref : new TextRef[]{question, distance, net, gun, elapsed, target, comparisonRef, trainingRequest, standingsRequest}) {
            if (ref == null) continue;
            if (ref.text() == null || ref.text().isBlank() || ref.text().length() > 48 || ref.turn() < 0
                    || ref.turn() >= turns.size() || ref.turn() > 0 && !continues()
                    || !turns.get(ref.turn()).contains(ref.text())) return false;
        }
        if (question != null && question.turn() != 0 || trainingRequest != null && trainingRequest.turn() != 0
                || standingsRequest != null && standingsRequest.turn() != 0) return false;
        if (distance != null && FinishResult.parse(distance.text()).meters() <= 0) return false;
        if (net != null && FinishResult.parse(net.text()).net() <= 0) return false;
        if (gun != null && FinishResult.parse(gun.text()).gun() <= 0) return false;
        if (elapsed != null && !FinishResult.parse(turns.get(elapsed.turn())).hasTime()) return false;
        return target == null || FinishResult.parse(turns.get(target.turn())).target() > 0;
    }
}
