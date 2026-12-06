package cn.watsonzhu.runagent.model;

/**
 * One cited-answer model completion. SALVAGED means the completion was cut before it ended and only its whole
 * paragraphs could be kept. EMPTY means not one whole paragraph was recovered.
 */
public record CitedGeneration(CitedBookAnswer answer, Outcome outcome) {
    public static final CitedGeneration EMPTY = new CitedGeneration(null, Outcome.EMPTY);

    public enum Outcome { PARSED, SALVAGED, EMPTY }
}
