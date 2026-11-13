package com.masonfire.bim;

import java.util.List;

/** 一条 SPF 数据实体：{@code #id=IFCXXX(p0,p1,...);}。类型名统一为大写。 */
public final class SpfEntity {

    private final long id;
    private final String type;
    private final List<SpfValue> params;

    public SpfEntity(long id, String type, List<SpfValue> params) {
        this.id = id;
        this.type = type;
        this.params = params;
    }

    public long id() {
        return id;
    }

    public String type() {
        return type;
    }

    public List<SpfValue> params() {
        return params;
    }

    public int paramCount() {
        return params.size();
    }

    /** 越界或不存在时返回 {@link SpfValue#ofNull()}，便于 B2 白名单按位置安全取值。 */
    public SpfValue param(int index) {
        if (index < 0 || index >= params.size()) {
            return SpfValue.ofNull();
        }
        return params.get(index);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("#").append(id).append("=").append(type).append('(');
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(params.get(i));
        }
        return sb.append(");").toString();
    }
}
