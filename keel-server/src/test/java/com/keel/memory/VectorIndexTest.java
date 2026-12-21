package com.keel.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.protocol.ItemQuery;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/** Run the offline SQL and real vector queries in a disposable database. No external model. */
@EnabledIfSystemProperty(named="keel.vector.tests",matches="true")
class VectorIndexTest {
    private static String docker(String... args) throws Exception {
        var cmd = new ProcessBuilder("docker").redirectErrorStream(true);
        cmd.command().addAll(java.util.List.of(args));
        var process = cmd.start();
        String output = new String(process.getInputStream().readAllBytes()).strip();
        assertEquals(0,process.waitFor(),output);
        return output;
    }

    @Test void preservesLegacyVersionsAndRepairsOnlyEnabledSources() throws Exception {
        var password = UUID.randomUUID().toString();
        var container = docker("run","--rm","--pull=never","-d","-p","127.0.0.1::5432",
                "-e","POSTGRES_PASSWORD="+password,"pgvector/pgvector:pg16");
        try {
            String address = docker("port",container,"5432/tcp");
            var db = new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:postgresql://"+address+"/postgres","postgres",password));
            await().atMost(15,TimeUnit.SECONDS).ignoreExceptions().until(() -> db.queryForObject("SELECT 1",Integer.class)==1);
            upgrade(db);
            verifyRebuild(db);
        } finally {
            docker("rm","-f",container);
        }
    }

    private void upgrade(JdbcTemplate db) throws Exception {
        db.execute(Files.readString(Path.of("src/main/resources/runtime.sql")));
        db.execute("""
                CREATE TABLE t_keel_memory(scope varchar(160) PRIMARY KEY,head bigint,facts jsonb);
                INSERT INTO t_keel_memory VALUES ('a',7,'{"city":{"value":"杭州","version":4}}'),('b',6,'{}');
                INSERT INTO t_keel_session(conversation_id,user_id,title,last_time,create_time,update_time)
                    VALUES('session','user','',now(),now(),now());
                INSERT INTO t_keel_message VALUES
                    ('q','session','USER','question',now(),now()),('a','session','ASSISTANT','answer',now(),now());
                INSERT INTO t_keel_run(id,user_id,conversation_id,agent_id,scope,request_id,request_fingerprint,
                    user_message_id,assistant_message_id,status,deadline_at,create_time,update_time)
                    VALUES('run','user','session','agent','a','request','hash','q','a','SUCCESS',now(),now(),now());
                CREATE TABLE t_keel_context_turn(run_id varchar(64) PRIMARY KEY,generation bigint,
                    revision bigint,dependencies bigint[],proposal jsonb);
                INSERT INTO t_keel_context_turn VALUES('run',1,7,'{4}',null);
                """);
        db.execute(Files.readString(Path.of("../deploy/upgrade-memory-items.sql")));
        db.execute(Files.readString(Path.of("src/main/resources/memory.sql")));
        db.execute(Files.readString(Path.of("../deploy/episodes.sql")));
        assertEquals("session",db.queryForObject("SELECT conversation_id FROM t_keel_context_turn",String.class));
        assertEquals(6L,db.queryForObject("SELECT head FROM t_keel_memory WHERE scope='b'",Long.class));
        assertEquals(4L,db.queryForObject("SELECT version FROM t_keel_memory_item",Long.class));
    }

    private void verifyRebuild(JdbcTemplate db) throws Exception {
        var service = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var calls = new AtomicInteger();
        service.createContext("/",exchange -> {
            calls.incrementAndGet();
            byte[] body = "{\"data\":[{\"embedding\":[1,0]}]}".getBytes();
            exchange.sendResponseHeaders(200,body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        });
        service.start();
        var url = URI.create("http://127.0.0.1:"+service.getAddress().getPort());
        var json = new ObjectMapper();
        var tx = new org.springframework.jdbc.support.JdbcTransactionManager(db.getDataSource());
        var index = new VectorIndex(db,tx,json,url,"new",true,true);
        try {
            new VectorIndex(db,tx,json,url,"old",true,false).sweep();
            assertEquals(0,calls.get());
            db.update("UPDATE t_keel_context_turn SET indexable=true");
            db.update("INSERT INTO t_keel_item_embedding VALUES('a',4,'old','[0,1,0]')");
            index.sweep();
            assertEquals(2,calls.get());
            index.sweep();
            assertEquals(2,calls.get());
            var q = ItemQuery.newBuilder().setSemantic("city").build();
            assertEquals("杭州",index.nearest("a",7,q,1000).rows().get(0).getValue());
            assertTrue(index.nearest("a",8,q,1000).rows().isEmpty());
            assertTrue(index.nearest("b",6,q,1000).rows().isEmpty());
            assertTrue(index.nearest("a",7,q.toBuilder().setSemanticOffset(1).build(),1000).rows().isEmpty());
            var request = new MemoryStore.Request("a","another","","lookup");
            var snapshot = new MemoryStore.Snapshot(7,java.util.Map.of());
            assertEquals("run",index.find(request,snapshot,10,0,1024).rows().get(0).getTurn().getRunId());
            assertTrue(index.find(request,snapshot,10,1,1024).rows().isEmpty());
            db.update("INSERT INTO t_keel_memory_item(scope,kind,item_key,version,body) VALUES('a','DOCUMENT','doc',6,'{}')");
            index.indexItem("a",6);
            var top = q.toBuilder().setLimit(1).build();
            var first = index.nearest("a",7,top,1024);
            assertTrue(first.more());
            assertEquals(6,first.rows().get(0).getVersion());
            var second = index.nearest("a",7,top.toBuilder().setSemanticOffset(1).build(),1024);
            assertFalse(second.more());
            assertEquals(4,second.rows().get(0).getVersion());
            assertEquals(1,db.queryForObject("SELECT count(*) FROM t_keel_episode",Integer.class));
            db.update("DELETE FROM t_keel_memory_item");
            assertEquals(0,db.queryForObject("SELECT count(*) FROM t_keel_item_embedding",Integer.class));
            index.sweep();
            assertEquals(0,db.queryForObject("SELECT count(*) FROM t_keel_episode",Integer.class));
        } finally {
            index.close();
            service.stop(0);
        }
    }
}
