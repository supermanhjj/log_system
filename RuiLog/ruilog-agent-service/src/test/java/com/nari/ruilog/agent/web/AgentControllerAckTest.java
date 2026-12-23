package com.nari.ruilog.agent.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.agent.security.AgentSecurity;

class AgentControllerAckTest {

    private static final class FakeJdbc extends JdbcTemplate {
        private final Map<String, Object> command;
        private final boolean allCommandsTerminal;
        final List<String> updates = new ArrayList<>();
        final List<Object[]> updateArgs = new ArrayList<>();

        FakeJdbc(Map<String, Object> command, boolean allCommandsTerminal) {
            this.command = command;
            this.allCommandsTerminal = allCommandsTerminal;
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            if (sql.contains("FROM log_collectors")) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("code", "collector-1");
                row.put("name", "采集器");
                row.put("tenant_allow", List.of("t1"));
                return List.of(row);
            }
            if (sql.contains("FROM agent_commands WHERE id = ?")) {
                return List.of(command);
            }
            return List.of();
        }

        @Override
        public int update(String sql, Object... args) {
            updates.add(sql);
            updateArgs.add(args);
            if (sql.contains("UPDATE agent_commands")) {
                return 1;
            }
            if (sql.contains("UPDATE agent_upgrade_tasks")) {
                return allCommandsTerminal ? 1 : 0;
            }
            return 0;
        }
    }

    private static AgentController controller(FakeJdbc jdbc) {
        return new AgentController(mock(AgentSecurity.class), jdbc, mock(HeartbeatStore.class),
                mock(LogStatsService.class));
    }

    @Test
    void duplicateAckDoesNotOverwriteTerminalStatus() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 10L);
        row.put("tenant_id", "t1");
        row.put("status", "acked");
        FakeJdbc jdbc = new FakeJdbc(row, true);

        Map<String, Object> out = controller(jdbc).ackCommand(10L, Map.of("status", "failed"),
                "collector-key");

        assertThat(out.get("status")).isEqualTo("acked");
        assertThat(jdbc.updates).isEmpty();
    }

    @Test
    void ackUsesAtomicUpgradeTaskCompletionCheck() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 10L);
        row.put("tenant_id", "t1");
        row.put("status", "pending");
        row.put("task_id", 99L);
        FakeJdbc jdbc = new FakeJdbc(row, true);

        Map<String, Object> out = controller(jdbc).ackCommand(10L, Map.of(
                "status", "acked", "detail", "done"), "collector-key");

        assertThat(out.get("status")).isEqualTo("acked");
        assertThat(jdbc.updates).hasSize(2);
        String upgradeSql = jdbc.updates.get(1);
        assertThat(upgradeSql).contains("UPDATE agent_upgrade_tasks")
                .contains("NOT EXISTS")
                .contains("status NOT IN ('acked','failed')")
                .contains("status <> 'completed'");
        assertThat(jdbc.updateArgs.get(1)).containsExactly(99L, 99L);
    }
}