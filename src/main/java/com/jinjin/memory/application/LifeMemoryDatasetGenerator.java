package com.jinjin.memory.application;

import com.jinjin.memory.domain.BenchmarkQuestion;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.util.SnowflakeIdGenerator;
import com.jinjin.memory.infrastructure.util.TitleGenerator;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** Generates a deterministic, China-based longitudinal life-memory dataset. */
public class LifeMemoryDatasetGenerator {
    private static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    private static final Instant CUTOFF = LocalDate.of(2026, 9, 20).atTime(20, 0).atZone(CHINA).toInstant();

    private static final String[] STAGES = {
            "小学", "初中", "高中", "大学", "实习", "第一份工作", "杭州工作", "上海工作",
            "租房生活", "家庭生活", "职业转型", "健康管理"
    };
    private static final String[] ACTIVITIES = {
            "第一次参加升旗仪式", "加入学校合唱队", "参加运动会", "准备期末考试", "参加中考",
            "准备高考", "填报高考志愿", "大学报到", "竞选班委", "参加计算机竞赛",
            "完成课程设计", "参加社团活动", "寻找实习", "参加校招", "签订劳动合同",
            "第一次独立租房", "办理居住证", "缴纳社保", "使用公积金", "负责项目上线",
            "处理线上故障", "参加职业培训", "回家过春节", "乘高铁出差", "办理银行卡",
            "考取驾驶证", "年度体检", "学习做饭", "规划旅行", "参加朋友婚礼"
    };
    private static final String[] PLACES = {
            "洛阳老城区", "洛阳涧西区", "郑州", "武汉", "杭州滨江", "杭州余杭", "上海浦东",
            "上海徐汇", "北京海淀", "南京鼓楼", "苏州工业园区", "西安雁塔", "成都高新",
            "长沙岳麓", "广州天河", "深圳南山", "开封", "青岛市南", "厦门思明", "重庆渝中"
    };
    private static final String[] PEOPLE = {
            "父亲陈建国", "母亲王秀兰", "外婆李桂芳", "舅舅王志强", "班主任李老师",
            "数学老师周老师", "同桌赵磊", "高中同学孙悦", "大学室友刘浩", "辅导员张老师",
            "社团同学何雨", "实习导师吴工", "同事黄晨", "项目经理宋敏", "产品经理郭宁",
            "房东许阿姨", "朋友马骏", "妻子林晓", "医生郑医生", "邻居杜师傅"
    };
    private static final String[] DETAILS = {
            "把重要材料装进蓝色文件袋", "约定在上午九点前到达", "使用黑色笔记本记录关键步骤",
            "最终选择了靠窗的位置", "提前一周列出了准备清单", "由李老师负责现场确认",
            "乘坐地铁二号线前往", "把联系电话写在报名表背面", "获得了一张盖有红章的证明",
            "和赵磊分在同一个小组", "午饭后完成了最后一次检查", "将结果同步给了家人",
            "使用尾号4821的旧公交卡", "把资料备份到了移动硬盘", "在社区服务中心办理手续",
            "因大雨推迟到了第二天", "最后采用了第二套方案", "费用通过支付宝完成支付",
            "回程乘坐了晚上七点的高铁", "在日历上标记了下一次复查日期"
    };
    private static final String[] SUBJECTS = {
            "语文", "数学", "英语", "物理", "化学", "生物", "历史", "地理", "政治", "信息技术",
            "数据结构", "计算机网络", "操作系统", "数据库", "Java", "Python", "Linux", "Git", "HTTP", "SQL",
            "个人所得税", "社会保险", "住房公积金", "劳动合同", "租房", "银行卡", "反诈", "消防安全", "急救", "交通安全"
    };
    private static final String[] FACTS = {
            "遇到引用内容时要保留原始出处和上下文", "解题后应检查单位、符号和边界条件",
            "重要账号应开启双重验证并使用不同密码", "数据库索引能提高查询速度但会增加写入成本",
            "事务需要关注原子性、一致性、隔离性和持久性", "劳动合同应明确岗位、薪资、期限和工作地点",
            "租房交接时应记录水电表读数并拍照留存", "收到陌生转账要求时应通过官方渠道再次核实",
            "油锅起火不能直接用水扑灭", "拨打急救电话时要说清地址、症状和联系电话",
            "高速列车应按车票信息核对车次与检票口", "身份证复印件应注明用途以降低被滥用风险",
            "使用公共无线网络时不要提交敏感账户信息", "规律睡眠和持续运动通常比突击锻炼更容易坚持",
            "报销前要核对发票抬头、金额和业务日期", "版本控制提交信息应说明改动目的而不是只写结果",
            "排查线上问题时先保存现场信息再进行修改", "备份只有经过恢复验证后才算真正有效",
            "阅读政策文件时要确认发布部门和生效日期", "与人沟通争议时先复述对方观点可以减少误解"
    };
    private static final String[] RELATION_ACTIONS = {
            "一起准备考试", "共同完成小组作业", "讨论高考志愿", "帮忙搬家", "参加家庭聚餐",
            "合作处理项目故障", "讨论租房合同", "一起乘高铁出行", "陪同去医院复查", "交流求职经验",
            "商量春节返乡安排", "共同制定旅行计划", "核对报销材料", "参加同学聚会", "讨论职业选择",
            "学习一道家常菜", "处理银行卡异常提醒", "参加社区志愿活动", "交换读书笔记", "确认婚礼安排"
    };
    private static final String[] DISTRACTOR_NAMES = {
            "张伟", "王芳", "李强", "赵敏", "刘洋", "周杰", "孙丽", "吴涛", "郑洁", "何军",
            "郭凯", "马宁", "冯雪", "许峰", "杜娟", "宋超", "唐静", "韩磊", "曹颖", "彭宇"
    };

    private final SnowflakeIdGenerator idGenerator;
    public LifeMemoryDatasetGenerator(SnowflakeIdGenerator idGenerator) {
        this.idGenerator = idGenerator;
    }

    public GeneratedLifeDataset generate(int count) {
        if (count < 1_000) {
            throw new IllegalArgumentException("人生数据集至少需要 1000 条，才能形成有效干扰和主题链。");
        }

        int lifeCount = count * 16 / 100;
        int knowledgeCount = count * 30 / 100;
        int relationshipCount = count * 10 / 100;
        int updateCount = count * 10 / 100;
        int duplicateCount = count * 14 / 100;
        int distractorCount = count - lifeCount - knowledgeCount - relationshipCount - updateCount - duplicateCount;
        int anchorCount = Math.min(200, Math.max(20, count / 250));

        List<MemoryEvent> events = new ArrayList<>(count);
        List<BenchmarkQuestion> questions = new ArrayList<>(anchorCount * 5);
        List<Anchor> anchors = new ArrayList<>(anchorCount);
        List<MemoryEvent> fillerBases = new ArrayList<>();

        for (int i = 0; i < anchorCount; i++) {
            Anchor anchor = createAnchor(i);
            anchors.add(anchor);
            events.add(anchor.initial());
        }
        for (int i = anchorCount; i < lifeCount; i++) {
            MemoryEvent event = createLifeEvent(i);
            events.add(event);
            fillerBases.add(event);
        }

        for (int i = 0; i < knowledgeCount; i++) {
            MemoryEvent event = createKnowledgeEvent(i);
            events.add(event);
            fillerBases.add(event);
        }
        for (int i = 0; i < relationshipCount; i++) {
            MemoryEvent event = createRelationshipEvent(i);
            events.add(event);
            fillerBases.add(event);
        }

        int updatesWritten = 0;
        for (Anchor anchor : anchors) {
            events.add(anchor.confirmation());
            events.add(anchor.finalEvent());
            questions.addAll(questionsFor(anchor));
            updatesWritten += 2;
        }
        for (int i = updatesWritten; i < updateCount; i++) {
            MemoryEvent base = fillerBases.get((i * 37) % fillerBases.size());
            events.add(createUpdateEvent(base, i));
        }

        int duplicatePoolSize = events.size();
        for (int i = 0; i < duplicateCount; i++) {
            MemoryEvent source = events.get((i * 53 + 17) % duplicatePoolSize);
            events.add(createDuplicateEvent(source, i));
        }
        for (int i = 0; i < distractorCount; i++) {
            events.add(createDistractorEvent(i));
        }

        if (events.size() != count) {
            throw new IllegalStateException("数据集数量错误，期望 " + count + "，实际 " + events.size());
        }
        return new GeneratedLifeDataset(List.copyOf(events), List.copyOf(questions));
    }

    private Anchor createAnchor(int index) {
        int year = 2001 + index % 25;
        String activity = ACTIVITIES[(index / PLACES.length) % ACTIVITIES.length];
        String place = PLACES[index % PLACES.length];
        String person = PEOPLE[(index + index / PLACES.length) % PEOPLE.length];
        String detail = DETAILS[(index * 13) % DETAILS.length];
        String revisedDetail = DETAILS[(index * 13 + 7) % DETAILS.length];
        String topic = "陈明" + year + "年" + place + activity;
        Instant occurred = date(year, index % 12 + 1, index % 27 + 1);
        Instant learned = clamp(occurred.plusSeconds((index % 5 == 0 ? 30L + index : index % 3) * 86_400L));

        String initialContent = year + "年，陈明在" + place + activity + "，当时" + person + "也在场，关键细节是" + detail + "。";
        MemoryEvent initial = event(topic, EventType.OBSERVATION, initialContent,
                List.of("人生经历", stageForYear(year)), List.of("陈明", person, place),
                "人生", stageForYear(year), activity, occurred, learned, "seed-life-anchor", 0.98);

        Instant confirmedAt = clamp(learned.plusSeconds((7L + index % 40) * 86_400L));
        String confirmationContent = "后来整理旧资料时，" + person + "确认陈明在" + place + activity
                + "这件事确实发生过，记录中的细节是" + detail + "。";
        MemoryEvent confirmation = event(topic, EventType.CONFIRMATION, confirmationContent,
                List.of("确认", "人生经历"), List.of("陈明", person, place),
                "人生", stageForYear(year), activity, confirmedAt, confirmedAt,
                "seed-life-anchor", 0.99);

        boolean correction = index % 2 == 0;
        Instant finalAt = clamp(confirmedAt.plusSeconds((10L + index % 60) * 86_400L));
        String finalContent = correction
                ? "之后查到盖章材料，纠正了陈明在" + place + activity + "的部分记忆：不是“" + detail + "”，最终应为“" + revisedDetail + "”。"
                : "之后陈明补充了在" + place + activity + "的后续信息：除“" + detail + "”外，还需要记住“" + revisedDetail + "”。";
        MemoryEvent finalEvent = event(topic, correction ? EventType.CORRECTION : EventType.UPDATE, finalContent,
                List.of(correction ? "纠正" : "更新", "人生经历"), List.of("陈明", person, place),
                "人生", stageForYear(year), activity, finalAt, finalAt,
                "seed-life-anchor", 1.0);

        return new Anchor(initial, confirmation, finalEvent, year, activity, place, person,
                correction ? revisedDetail : detail + "；" + revisedDetail);
    }

    private List<BenchmarkQuestion> questionsFor(Anchor anchor) {
        MemoryEvent initial = anchor.initial();
        MemoryEvent latest = anchor.finalEvent();
        return List.of(
                question("FACT", "陈明在" + anchor.place() + anchor.activity() + "，最终准确的关键细节是什么？",
                        latest, anchor.answer()),
                question("PARAPHRASE", "回想陈明在" + anchor.place() + "那次" + anchor.activity() + "，后来核定的信息是什么？",
                        latest, anchor.answer()),
                question("TEMPORAL_OCCURRED", "陈明在" + anchor.place() + anchor.activity() + "实际发生在什么时候？",
                        initial, initial.displayOccurredTime()),
                question("TEMPORAL_LEARNED", "陈明是什么时候知道自己在" + anchor.place() + anchor.activity() + "这段记录的？",
                        initial, initial.displayLearnedTime()),
                new BenchmarkQuestion(
                        idGenerator.nextIdString(), "MULTI_HOP_UPDATE",
                        "与" + anchor.person() + "有关、" + anchor.year()
                                + "年发生在" + anchor.place() + "的经历，最终版本是什么？",
                        latest.topicKey(), List.of(latest.id()), anchor.answer(),
                        latest.occurredTime().start(), latest.learnedAt()
                )
        );
    }

    private BenchmarkQuestion question(String category, String query, MemoryEvent expected, String answer) {
        return new BenchmarkQuestion(
                idGenerator.nextIdString(), category, query, expected.topicKey(), List.of(expected.id()), answer,
                expected.occurredTime().start(), expected.learnedAt()
        );
    }

    private MemoryEvent createLifeEvent(int index) {
        int episode = index % 1_300;
        int year = 2000 + episode % 26;
        String activity = ACTIVITIES[(episode * 7) % ACTIVITIES.length];
        String place = PLACES[(episode * 11) % PLACES.length];
        String person = PEOPLE[(episode * 13) % PEOPLE.length];
        String detail = DETAILS[(index * 17) % DETAILS.length];
        String topic = "陈明生活事件" + episode + activity;
        Instant occurred = date(year, index % 12 + 1, index % 27 + 1);
        String content = year + "年，陈明在" + place + "的" + stageForYear(year) + "阶段" + activity
                + "。" + person + "参与其中，陈明记得" + detail + "。";
        return event(topic, EventType.OBSERVATION, content,
                List.of("人生经历", stageForYear(year)), List.of("陈明", person, place),
                "人生", stageForYear(year), activity, occurred, clamp(occurred.plusSeconds((index % 8) * 86_400L)),
                "seed-life", 0.93);
    }

    private MemoryEvent createKnowledgeEvent(int index) {
        String subject = SUBJECTS[index % SUBJECTS.length];
        String fact = FACTS[(index / SUBJECTS.length) % FACTS.length];
        int variant = index / (SUBJECTS.length * FACTS.length);
        int year = 2007 + index % 19;
        String context = switch (variant % 5) {
            case 0 -> "课堂笔记";
            case 1 -> "工作培训";
            case 2 -> "实际办事";
            case 3 -> "阅读资料";
            default -> "复盘总结";
        };
        String topic = "知识" + subject + ((index / SUBJECTS.length) % FACTS.length);
        Instant occurred = date(year, index % 12 + 1, index % 27 + 1);
        String content = year + "年，陈明通过" + context + "学习了" + subject + "知识：" + fact
                + "。他把这条内容记在第" + (variant % 12 + 1) + "册笔记中。";
        return event(topic, EventType.OBSERVATION, content,
                List.of("知识", subject), List.of("陈明", subject),
                "学习", subject, subject, occurred, occurred, "seed-life-knowledge", 0.96);
    }

    private MemoryEvent createRelationshipEvent(int index) {
        String person = PEOPLE[index % PEOPLE.length];
        String action = RELATION_ACTIONS[(index / PEOPLE.length) % RELATION_ACTIONS.length];
        String place = PLACES[(index * 3) % PLACES.length];
        int cycle = index / (PEOPLE.length * RELATION_ACTIONS.length);
        int year = 2005 + index % 21;
        String topic = "陈明与" + person + action;
        Instant occurred = date(year, index % 12 + 1, index % 27 + 1);
        String content = year + "年，陈明和" + person + "在" + place + action + "，第" + (cycle + 1)
                + "次记录中提到：" + DETAILS[(index * 5) % DETAILS.length] + "。";
        return event(topic, EventType.ACTION, content,
                List.of("人际关系", action), List.of("陈明", person, place),
                "人际", action, person, occurred, occurred, "seed-life-relationship", 0.94);
    }

    private MemoryEvent createUpdateEvent(MemoryEvent base, int index) {
        Instant occurred = clamp(base.learnedAt().plusSeconds((30L + index % 700) * 86_400L));
        String content = "关于“" + base.title() + "”的后续记录：陈明第" + (index + 1)
                + "次核对时补充，" + DETAILS[(index * 19) % DETAILS.length] + "。";
        return event(base.topicKey(), EventType.UPDATE, content,
                List.of("更新", "后续记录"), base.entities(),
                base.schemaLabel(), base.themeLabel(), base.conceptLabel(), occurred, occurred,
                "seed-life-update", 0.92);
    }

    private MemoryEvent createDuplicateEvent(MemoryEvent source, int index) {
        Instant learned = clamp(source.learnedAt().plusSeconds((1L + index % 1_000) * 86_400L));
        String content = "陈明后来整理第" + (index % 20 + 1) + "本旧笔记时再次写到：" + source.content();
        return event(source.topicKey(), EventType.OBSERVATION, content,
                source.tags(), source.entities(), source.schemaLabel(), source.themeLabel(), source.conceptLabel(),
                source.occurredTime().start(), learned, "seed-life-duplicate", 0.78);
    }

    private MemoryEvent createDistractorEvent(int index) {
        String name = DISTRACTOR_NAMES[index % DISTRACTOR_NAMES.length];
        String activity = ACTIVITIES[(index * 7) % ACTIVITIES.length];
        String place = PLACES[(index * 11) % PLACES.length];
        String person = PEOPLE[(index * 13) % PEOPLE.length];
        String detail = DETAILS[(index * 17 + 3) % DETAILS.length];
        int year = 2001 + index % 25;
        Instant occurred = date(year, index % 12 + 1, index % 27 + 1);
        String content = year + "年，" + name + "在" + place + activity + "，" + person
                + "也在场，但这不是陈明的经历。关键细节是" + detail + "。";
        return event(name + year + place + activity, EventType.OBSERVATION, content,
                List.of("干扰记忆", stageForYear(year)), List.of(name, person, place),
                "他人经历", stageForYear(year), activity, occurred, occurred, "seed-life-distractor", 0.9);
    }

    private MemoryEvent event(
            String topic,
            EventType type,
            String content,
            List<String> tags,
            List<String> entities,
            String schema,
            String theme,
            String concept,
            Instant occurred,
            Instant learned,
            String source,
            double confidence
    ) {
        return new MemoryEvent(
                idGenerator.nextIdString(), topic, type, TitleGenerator.title(content), content,
                List.copyOf(tags), List.copyOf(entities), schema, theme, concept, List.of(),
                dayRange(occurred, confidence),
                learned, source, confidence, false
        );
    }

    private String stageForYear(int year) {
        if (year <= 2006) return "童年与小学";
        if (year <= 2012) return "中学阶段";
        if (year <= 2016) return "大学阶段";
        if (year <= 2020) return "职业起步";
        return "工作与家庭";
    }

    private Instant date(int year, int month, int day) {
        return LocalDate.of(year, month, Math.min(day, 28)).atTime(12, 0).atZone(CHINA).toInstant();
    }

    private Instant clamp(Instant value) {
        return value.isAfter(CUTOFF) ? CUTOFF : value;
    }

    private TemporalRange dayRange(Instant value, double confidence) {
        LocalDate date = value.atZone(CHINA).toLocalDate();
        Instant start = date.atStartOfDay(CHINA).toInstant();
        Instant end = date.plusDays(1).atStartOfDay(CHINA).toInstant().minusNanos(1);
        return new TemporalRange(start, end, TemporalPrecision.DAY, date.toString(), confidence);
    }

    private record Anchor(
            MemoryEvent initial,
            MemoryEvent confirmation,
            MemoryEvent finalEvent,
            int year,
            String activity,
            String place,
            String person,
            String answer
    ) {
    }
}
