package cn.watsonzhu.runagent.rag;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.ai.document.Document;

final class BookEvidenceReranker {
    private static final Pattern TERMS = Pattern.compile("\\p{IsHan}+|[a-z0-9]+");
    private static final int RRF_CONSTANT = 10;

    private BookEvidenceReranker() { }

    static List<Document> rank(String query, List<Document> candidates) {
        Set<String> queryTerms = terms(query);
        if (queryTerms.isEmpty()) return candidates;

        var lexical = new ArrayList<Match>();
        for (int i = 0; i < candidates.size(); i++) {
            var document = candidates.get(i);
            int score = matches(queryTerms, terms(KnowledgeSearchService.bookExcerpt(document.getText())))
                    + 2 * matches(queryTerms, terms(KnowledgeSearchService.metadata(document, "chapter")));
            if (score > 0) lexical.add(new Match(i, score));
        }
        if (lexical.isEmpty()) return candidates;
        lexical.sort(Comparator.comparingInt(Match::score).reversed());
        var lexicalRanks = new HashMap<Integer, Integer>();
        for (int i = 0; i < lexical.size(); i++) lexicalRanks.put(lexical.get(i).vectorIndex(), i + 1);

        return java.util.stream.IntStream.range(0, candidates.size()).boxed()
                .sorted(Comparator.<Integer>comparingDouble(index -> fusedScore(index, lexicalRanks.get(index))).reversed())
                .map(candidates::get).toList();
    }

    private static double fusedScore(int vectorIndex, Integer lexicalRank) {
        // 用排名融合避免直接相加不同量纲的分数。向量排名权重更大，缺少词面命中仍保留向量贡献。
        double vector = 2.0 / (RRF_CONSTANT + vectorIndex + 1);
        return lexicalRank == null ? vector : vector + 1.0 / (RRF_CONSTANT + lexicalRank);
    }

    private static int matches(Set<String> query, Set<String> candidates) {
        return (int) query.stream().filter(candidates::contains).count();
    }

    private static Set<String> terms(String text) {
        if (text == null || text.isBlank()) return Set.of();
        var tokens = new HashSet<String>();
        var matcher = TERMS.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group();
            if (Character.UnicodeScript.of(token.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] han = token.codePoints().toArray();
                for (int i = 0; i < han.length - 1; i++) tokens.add(new String(han, i, 2));
            } else {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private record Match(int vectorIndex, int score) { }
}
