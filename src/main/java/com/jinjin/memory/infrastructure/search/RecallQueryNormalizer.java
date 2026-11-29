package com.jinjin.memory.infrastructure.search;

import com.jinjin.memory.infrastructure.util.TextNormalizer;

/** Normalizes common spoken recall questions into stable retrieval cues. */
public final class RecallQueryNormalizer {
    private RecallQueryNormalizer() {
    }

    public static String normalize(String query) {
        return TextNormalizer.normalize(query == null ? "" : query)
                .replace("考上了哪所大学", "考入大学")
                .replace("考上哪所大学", "考入大学")
                .replace("考上的大学", "考入大学")
                .replace("考上了大学", "考入大学")
                .replace("考上大学", "考入大学")
                .replace("被哪所大学录取", "考入大学")
                .replace("被什么大学录取", "考入大学")
                .replace("被大学录取", "考入大学")
                .replace("什么时候", "")
                .replace("什么时间", "")
                .replace("哪一年", "")
                .replace("哪年", "")
                .replace("何时", "")
                .replace("时间", "");
    }
}
