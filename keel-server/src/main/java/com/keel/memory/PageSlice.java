package com.keel.memory;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.MessageLite;
import com.keel.protocol.MemoryPage;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.ArrayList;
import java.util.List;

/** Read a bounded prefix inside a read transaction. The first excluded row is only a lookahead. */
record PageSlice<T extends MessageLite>(List<T> rows, boolean more) {
    static final int HISTORY = 3 * 1024 * 1024;
    private static final int MAX = 4 * 1024 * 1024;
    static int remaining(MemoryPage.Builder page) {
        // Reserve room for all int64 cursors, including a cursor not yet known when reading a row.
        return MAX - 64 - page.build().getSerializedSize();
    }

    static <T extends MessageLite> PageSlice<T> read(JdbcTemplate db, int field, int bytes, int limit,
                                                     String sql, RowMapper<T> mapper, Object... args) {
        return db.query(sql, ps -> {
            ps.setFetchSize(32);
            new ArgumentPreparedStatementSetter(args).setValues(ps);
        }, rs -> {
            var rows = new ArrayList<T>();
            int left = bytes;
            while (rs.next()) {
                if (rows.size() == limit) return new PageSlice<>(rows,true);
                T row = mapper.mapRow(rs,rows.size());
                left -= CodedOutputStream.computeMessageSize(field,row);
                if (left < 0) {
                    if (rows.isEmpty()) throw new IllegalArgumentException("单条记忆超出响应预算");
                    return new PageSlice<>(rows,true);
                }
                rows.add(row);
            }
            return new PageSlice<>(rows,false);
        });
    }
}
