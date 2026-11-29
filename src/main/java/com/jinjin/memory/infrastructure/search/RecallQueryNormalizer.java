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
                .replace("时间", "")
                .replace("会不会有问题", "")
                .replace("有没有问题", "")
                .replace("要注意什么", "")
                .replace("现在什么", "")
                .replace("目前什么", "")
                .replace("是多少", "")
                .replace("是什么", "")
                .replace("有哪些", "")
                .replace("怎么办", "")
                .replace("什么", "");
    }
}
