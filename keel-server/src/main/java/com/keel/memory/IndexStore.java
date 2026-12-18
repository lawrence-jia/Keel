package com.keel.memory;

import com.keel.protocol.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
record IndexStore(JdbcTemplate db) {
    static final String COLUMNS = """
            SELECT i.kind,i.item_key,i.version,
                   CASE WHEN i.kind='FACT' THEN i.body #>> '{}' ELSE i.body::text END,
                   coalesce(i.source_run_id,''),i.dependencies
            FROM t_keel_memory_item i
            """;

    static final RowMapper<MemoryItem> ITEM = (rs,n) -> MemoryItem.newBuilder()
            .setKind(ItemKind.valueOf(rs.getString(1))).setKey(rs.getString(2)).setVersion(rs.getLong(3))
            .setValue(rs.getString(4)).setSourceRunId(rs.getString(5))
            .addAllDependencies(Arrays.asList((Long[])rs.getArray(6).getArray())).build();

    void validate(ItemQuery q) {
        if (q.getKind() == ItemKind.UNRECOGNIZED || q.getKey().length() > 100 || q.getBefore() < 0
                || q.getLimit() < 0 || q.getLimit() > 20
                || q.hasText() && (q.getText().isBlank() || q.getText().length() > 512)
                || q.hasSemantic() && (q.getSemantic().isBlank() || q.getSemantic().length() > 4000 || q.getBefore() != 0))
            throw new IllegalArgumentException("记忆条目查询无效");
    }

    static int limit(ItemQuery q) { return q.getLimit() == 0 ? 10 : q.getLimit(); }

    static String filters(ItemQuery q, List<Object> args) {
        String sql = "";
        if (q.getKind() != ItemKind.ANY) {
            sql += " AND i.kind=?";
            args.add(q.getKind().name());
        }
        if (!q.getKey().isEmpty()) {
            sql += " AND i.item_key=?";
            args.add(q.getKey());
        }
        return sql;
    }

    void lookup(String scope, ItemQuery query, MemoryPage.Builder result) {
        var args = new ArrayList<Object>();
        args.add(scope);
        String sql = COLUMNS + " WHERE i.scope=?" + filters(query,args);
        if (query.getBefore() > 0) {
            sql += " AND i.version<?";
            args.add(query.getBefore());
        }
        if (query.hasText()) {
            String text = query.getText().strip();
            // The simple dictionary does not segment Chinese. Match a literal phrase in this scope.
            sql += text.codePoints().anyMatch(Character::isIdeographic)
                    ? " AND strpos(i.item_key || ' ' || i.body::text,?)>0"
                    : " AND to_tsvector('simple',i.item_key || ' ' || i.body::text) @@ plainto_tsquery('simple',?)";
            args.add(text);
        }
        int limit = limit(query);
        args.add(limit+1);
        var rows = db.query(sql + " ORDER BY i.version DESC LIMIT ?",ITEM,args.toArray());
        if (rows.size() > limit) result.setNextItemBefore(rows.get(limit-1).getVersion());
        result.addAllItems(rows.subList(0,Math.min(limit,rows.size())));
    }
}
