package cn.watsonzhu.runagent.model.running;

import java.util.List;

public record PublicActivityProfile(double medianDistanceKm, double longestDistanceKm,
                                    Integer minPaceSecondsPerKm, Integer maxPaceSecondsPerKm,
                                    int locatedRunCount, List<Location> locations) {
    public record Location(String level, String name, String province, int runCount, double distanceKm) {}
}
