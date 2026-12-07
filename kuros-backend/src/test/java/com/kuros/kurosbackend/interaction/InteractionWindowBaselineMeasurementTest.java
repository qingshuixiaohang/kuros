package com.kuros.kurosbackend.interaction;

import com.kuros.kurosbackend.interaction.event.InteractionEvent;
import com.kuros.kurosbackend.interaction.event.InteractionType;
import com.kuros.kurosbackend.interaction.service.InteractionProjectionService;
import com.kuros.kurosbackend.post.domain.CommunityPost;
import com.kuros.kurosbackend.post.domain.PostType;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt in with -Dkuros.it.bench=true; writes measurements under .scratch/.../measurements. */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@Tag("interaction-window-bench")
@EnabledIfSystemProperty(named = "kuros.it.bench", matches = "true")
class InteractionWindowBaselineMeasurementTest {
    private static final int EVENTS = 1_000;
    @Container static GenericContainer<?> mysql = new GenericContainer<>("mysql:8.0")
            .withEnv("MYSQL_ROOT_PASSWORD", "test-password").withEnv("MYSQL_DATABASE", "kuros")
            .withExposedPorts(3306).waitingFor(Wait.forSuccessfulCommand("mysqladmin ping -h 127.0.0.1 -uroot -ptest-password").withStartupTimeout(Duration.ofMinutes(2)));
    @Container static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/kuros?allowPublicKeyRetrieval=true&useSSL=false");
        r.add("spring.datasource.username", () -> "root"); r.add("spring.datasource.password", () -> "test-password");
        r.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        r.add("spring.data.redis.host", redis::getHost); r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }
    @Autowired InteractionProjectionService projection;
    @Autowired CommunityPostRepository posts;
    @Autowired JdbcTemplate jdbc;
    @Autowired jakarta.persistence.EntityManagerFactory emf;

    @Test void measureLegacyApply() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("kuros.it.bench"), "Enable with -Dkuros.it.bench=true");
        var csv = new StringBuilder("run,scenario,events_count,concurrency,hibernate_statements_count,commits_count,innodb_row_lock_waits_count,avg_lock_wait_ms,p50_us,p95_us,p99_us,events_per_sec,relation_rows,like_count,favorite_count,operation_rows,correct\n");
        var summary = new StringBuilder("# Interaction apply baseline\n\nFixed load: 1,000 events, 100 posts, 500 users; concurrency 1. JDK: ").append(System.getProperty("java.version")).append("; MySQL image: mysql:8.0; containers: Testcontainers, Redis 7-alpine.\n\nCommand (from repository root): `cd kuros-backend; .\\mvnw.cmd -Dtest=InteractionWindowBaselineMeasurementTest '-Dkuros.it.bench=true' test`\n\nThree-run medians are listed per scenario.\n\n");
        var stats = emf.unwrap(SessionFactory.class).getStatistics(); stats.setStatisticsEnabled(true);
        for (String scenario : new String[]{"all_like", "mixed"}) {
            var rows = new ArrayList<long[]>();
            for (int run=1; run<=3; run++) rows.add(measure(scenario, run, csv, stats));
            summary.append("## ").append(scenario).append("\n\nMedian p50/p95/p99 (µs): ").append(median(rows,0)).append(" / ").append(median(rows,1)).append(" / ").append(median(rows,2)).append("; throughput median (events/sec): ").append(median(rows,3)).append(".\n\n");
        }
        stats.setStatisticsEnabled(false);
        Path dir=Path.of("..", ".scratch", "interaction-window-aggregation", "measurements"); Files.createDirectories(dir);
        Files.writeString(dir.resolve("baseline-"+java.time.LocalDate.now()+".csv"), csv);
        Files.writeString(dir.resolve("baseline-summary.md"), summary);
    }
    private long[] measure(String scenario, int run, StringBuilder csv, org.hibernate.stat.Statistics stats) {
        jdbc.update("delete from interaction_operations"); jdbc.update("delete from post_likes"); jdbc.update("delete from post_favorites");
        var postIds=new ArrayList<String>(); var users=new ArrayList<String>();
        for(int i=0;i<100;i++){var p=posts.save(CommunityPost.publish(UUID.randomUUID().toString(), PostType.GUIDE,"bench","bench","bench","bench", LocalDateTime.now())); postIds.add(p.getId());}
        for(int i=0;i<500;i++) users.add(UUID.randomUUID().toString());
        long commits=status("Com_commit"), lockWaits=status("Innodb_row_lock_waits"), lockTime=status("Innodb_row_lock_time");
        stats.clear(); long[] nanos=new long[EVENTS]; long startAll=System.nanoTime();
        for(int i=0;i<EVENTS;i++){
            InteractionType type = scenario.equals("all_like") ? InteractionType.LIKE : mixedType(i);
            int pair = scenario.equals("all_like") ? i : i < 500 ? (i/2)%250 : ((i-500)/2)%250;
            var event=InteractionEvent.of(postIds.get(pair%100), users.get(pair%500), type);
            long start=System.nanoTime(); projection.apply(event); nanos[i]=System.nanoTime()-start;
        }
        long elapsed=System.nanoTime()-startAll; Arrays.sort(nanos);
        long relation=jdbc.queryForObject("select (select count(*) from post_likes)+(select count(*) from post_favorites)",Long.class);
        long like=postIds.stream().mapToLong(id->jdbc.queryForObject("select like_count from posts where id=?",Long.class,id)).sum();
        long favorite=postIds.stream().mapToLong(id->jdbc.queryForObject("select favorite_count from posts where id=?",Long.class,id)).sum();
        long operations=jdbc.queryForObject("select count(*) from interaction_operations",Long.class);
        boolean correct=operations==EVENTS && (scenario.equals("all_like") ? relation==EVENTS && like==EVENTS && favorite==0 : relation==500 && like==250 && favorite==250);
        assertThat(correct).as("persisted relation/count correctness").isTrue();
        long p50=nanos[499]/1000,p95=nanos[949]/1000,p99=nanos[989]/1000, throughput=EVENTS*1_000_000_000L/elapsed;
        long waits=delta("Innodb_row_lock_waits",lockWaits), waitTimeMs=delta("Innodb_row_lock_time",lockTime);
        long avgWaitMs=waits<0||waitTimeMs<0?-1:waits==0?0:waitTimeMs/waits;
        csv.append(run).append(',').append(scenario).append(',').append(EVENTS).append(",1,").append(stats.getPrepareStatementCount()).append(',').append(status("Com_commit")-commits).append(',').append(waits).append(',').append(avgWaitMs).append(',').append(p50).append(',').append(p95).append(',').append(p99).append(',').append(throughput).append(',').append(relation).append(',').append(like).append(',').append(favorite).append(',').append(operations).append(',').append(correct).append('\n');
        return new long[]{p50,p95,p99,throughput};
    }
    private static InteractionType mixedType(int i){ if(i<500)return i%2==0?InteractionType.LIKE:InteractionType.UNLIKE; return i%2==0?InteractionType.LIKE:InteractionType.FAVORITE; }
    private long status(String name){try{return jdbc.queryForObject("show global status like '"+name+"'",(rs,n)->Long.parseLong(rs.getString(2)));}catch(Exception ignored){return -1;}}
    private long delta(String n,long before){long after=status(n);return before<0||after<0?-1:after-before;}
    private static long median(java.util.List<long[]> rows,int col){return rows.stream().mapToLong(r->r[col]).sorted().skip(1).findFirst().orElse(0);}
}
