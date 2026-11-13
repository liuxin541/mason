package com.masonfire.bim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SPF 解析产物中间模型（B1）。
 *
 * <p>注意：{@link #entities()} 只保留白名单内的实体（构造 {@link SpfParser} 时传入），
 * 而 {@link #countOf(String)} 统计的是**全部**实体类型——大文件（如 6.4 MB / 10 万实体）
 * 可在低内存下先摸清类型分布，再由 B2 只解析需要的白名单实体。
 */
public final class SpfModel {

    private final String schema;
    private final Map<Long, SpfEntity> entities;
    private final Map<String, Long> typeCounts;
    private final List<String> warnings;

    public SpfModel(String schema, Map<Long, SpfEntity> entities,
                    Map<String, Long> typeCounts, List<String> warnings) {
        this.schema = schema;
        this.entities = Collections.unmodifiableMap(new LinkedHashMap<Long, SpfEntity>(entities));
        this.typeCounts = Collections.unmodifiableMap(new LinkedHashMap<String, Long>(typeCounts));
        this.warnings = Collections.unmodifiableList(new ArrayList<String>(warnings));
    }

    /** ISO-10303-21 HEADER 的 FILE_SCHEMA，例如 {@code IFC2X3}；缺失时为 {@code UNKNOWN}。 */
    public String schema() {
        return schema;
    }

    public Map<Long, SpfEntity> entities() {
        return entities;
    }

    public SpfEntity entity(long id) {
        return entities.get(id);
    }

    public int retainedEntityCount() {
        return entities.size();
    }

    /** 全量实体类型计数（不受白名单过滤影响）。 */
    public Map<String, Long> typeCounts() {
        return typeCounts;
    }

    public long countOf(String type) {
        Long n = typeCounts.get(type == null ? "" : type.toUpperCase(java.util.Locale.ROOT));
        return n == null ? 0L : n.longValue();
    }

    public long totalEntityCount() {
        long sum = 0L;
        for (Long n : typeCounts.values()) {
            sum += n.longValue();
        }
        return sum;
    }

    /** 非致命问题（重复 id、未知转义等），不阻断解析。 */
    public List<String> warnings() {
        return warnings;
    }
}
