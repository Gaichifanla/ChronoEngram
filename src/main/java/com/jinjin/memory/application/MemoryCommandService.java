package com.jinjin.memory.application;

import com.jinjin.memory.domain.ConsolidationReport;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.LifeSeedResult;

import java.io.IOException;

public interface MemoryCommandService {
    MemoryEvent add(String content) throws IOException;

    int seedBasicKnowledge(int count) throws IOException;

    LifeSeedResult seedLifeMemories(int count) throws IOException;

    int seedCanonicalLifeStory() throws IOException;

    int reindexGraph() throws IOException;

    int reindexKeywords() throws IOException;

    int rebuildAssociativeMemory() throws IOException;

    /** 执行 LSM 风格稀疏联想巩固：major=false 为增量 Minor，major=true 为全量 Major 合并压缩。 */
    ConsolidationReport consolidateAssociativeMemory(boolean major) throws IOException;

    /** 为缺失 embedding 的记忆批量补向量；limit<=0 表示不限制条数。 */
    int backfillEmbeddings(int limit, boolean force) throws IOException;

    boolean deleteByPrefix(String idPrefix) throws IOException;
}
