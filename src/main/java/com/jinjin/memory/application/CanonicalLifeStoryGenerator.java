package com.jinjin.memory.application;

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

/** A small, coherent gold timeline kept separate from generated load-test noise. */
final class CanonicalLifeStoryGenerator {
    private static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    private final SnowflakeIdGenerator idGenerator;

    CanonicalLifeStoryGenerator(SnowflakeIdGenerator idGenerator) {
        this.idGenerator = idGenerator;
    }

    List<MemoryEvent> generate() {
        List<MemoryEvent> events = new ArrayList<>();
        events.add(event("陈明出生", "1995年3月18日，陈明出生于河南洛阳。",
                "成长", "童年", "出生", date(1995, 3, 18), "出生", "洛阳"));
        events.add(event("陈明小学入学", "2001年9月1日，陈明进入洛阳市实验小学读一年级。",
                "学习", "小学", "小学入学", date(2001, 9, 1), "小学", "洛阳市实验小学"));
        events.add(event("陈明初中入学", "2007年9月1日，陈明进入洛阳市第二中学读初中。",
                "学习", "初中", "初中入学", date(2007, 9, 1), "初中", "洛阳市第二中学"));
        events.add(event("陈明高中入学", "2010年9月1日，陈明进入洛阳市第一高级中学读高中。",
                "学习", "高中", "高中入学", date(2010, 9, 1), "高中", "洛阳市第一高级中学"));
        events.add(event("陈明参加高考", "2013年6月7日，陈明在洛阳参加全国普通高等学校招生统一考试。",
                "学习", "高中", "参加高考", date(2013, 6, 7), "高考", "洛阳"));
        events.add(event("陈明大学录取", "2013年7月18日，陈明收到武汉理工大学计算机科学与技术专业录取通知书，正式考入大学。",
                "学习", "大学", "大学录取", date(2013, 7, 18), "考入大学", "考上大学", "被大学录取", "大学录取", "武汉理工大学"));
        events.add(event("陈明大学报到", "2013年9月5日，陈明到武汉理工大学报到，开始本科学习。",
                "学习", "大学", "大学报到", date(2013, 9, 5), "大学报到", "武汉理工大学"));
        events.add(event("陈明大学毕业", "2017年6月28日，陈明从武汉理工大学计算机科学与技术专业本科毕业。",
                "学习", "大学", "大学毕业", date(2017, 6, 28), "本科毕业", "武汉理工大学"));
        events.add(event("陈明第一份工作", "2017年7月10日，陈明在郑州一家软件公司入职，开始第一份全职工作。",
                "工作", "职业起步", "第一份工作", date(2017, 7, 10), "入职", "郑州"));
        events.add(event("陈明迁居杭州", "2020年4月12日，陈明搬到杭州滨江，并进入一家互联网公司从事后端开发。",
                "工作", "杭州工作", "迁居杭州", date(2020, 4, 12), "杭州", "后端开发"));
        events.add(event("陈明驾照", "2021年8月20日，陈明在杭州通过机动车驾驶人考试并取得C1驾驶证。",
                "生活", "证件", "取得驾照", date(2021, 8, 20), "驾驶证", "杭州"));
        events.add(event("陈明项目上线", "2022年11月15日，陈明负责的订单系统完成首次正式上线。",
                "工作", "项目", "订单系统上线", date(2022, 11, 15), "项目上线", "订单系统"));
        events.add(event("陈明购房", "2024年5月26日，陈明在杭州余杭签订首套住房购房合同。",
                "生活", "居住", "购买住房", date(2024, 5, 26), "购房", "杭州余杭"));
        events.add(event("陈明技术负责人", "2025年3月3日，陈明开始担任后端技术负责人。",
                "工作", "职业发展", "担任技术负责人", date(2025, 3, 3), "技术负责人"));
        return List.copyOf(events);
    }

    private MemoryEvent event(
            String topic,
            String content,
            String schema,
            String theme,
            String concept,
            Instant occurred,
            String... cues
    ) {
        List<String> tags = new ArrayList<>(List.of("陈明人生主线", theme, concept));
        tags.addAll(List.of(cues));
        List<String> entities = new ArrayList<>(List.of("陈明"));
        entities.addAll(List.of(cues));
        return new MemoryEvent(
                idGenerator.nextIdString(), topic, EventType.OBSERVATION,
                TitleGenerator.title(content), content, List.copyOf(tags), List.copyOf(entities),
                schema, theme, concept, List.of(), dayRange(occurred), occurred,
                "seed-life-story", 1.0, false
        );
    }

    private Instant date(int year, int month, int day) {
        return LocalDate.of(year, month, day).atTime(12, 0).atZone(CHINA).toInstant();
    }

    private TemporalRange dayRange(Instant value) {
        LocalDate date = value.atZone(CHINA).toLocalDate();
        Instant start = date.atStartOfDay(CHINA).toInstant();
        Instant end = date.plusDays(1).atStartOfDay(CHINA).toInstant().minusNanos(1);
        return new TemporalRange(start, end, TemporalPrecision.DAY, date.toString(), 1.0);
    }
}
