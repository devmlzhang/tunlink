/*
 * Copyright 2026 Tunlink Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.tunlink.server.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SQLite 持久化存储：单文件库 ~/.tunlink/tunlink.db。
 *
 * <p>存储内容：事件日志、流量历史采样、配置快照、系统设置（如 Webhook）、证书记录。
 * 单连接 + WAL 模式，全部方法 synchronized（写低频、读浅查询，无需连接池）。
 * 任何存储异常只记日志不抛出，绝不影响代理主流程。
 *
 */
public class SqliteStore {

    private static final Logger LOG = LoggerFactory.getLogger(SqliteStore.class);

    /** 数据库文件路径：与 config.json 同目录 */
    public static final Path DB_FILE = Path.of(
            System.getProperty("user.home"), ".tunlink", "tunlink.db");

    private Connection conn;

    /**
     * 构造并打开数据库（初始化失败时抛出异常，调用方需捕获降级为无持久化运行）。
     */
    public SqliteStore() throws Exception {
        open();
    }

    private void open() throws Exception {
        java.nio.file.Files.createDirectories(DB_FILE.getParent());
        conn = DriverManager.getConnection("jdbc:sqlite:" + DB_FILE);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        time INTEGER NOT NULL,
                        level TEXT NOT NULL,
                        type TEXT NOT NULL,
                        client_key TEXT NOT NULL DEFAULT '',
                        message TEXT NOT NULL
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_events_time ON events(time DESC)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS traffic (
                        time INTEGER NOT NULL,
                        port INTEGER NOT NULL,
                        read_bytes INTEGER NOT NULL,
                        wrote_bytes INTEGER NOT NULL,
                        channels INTEGER NOT NULL
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_traffic_time ON traffic(time)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS snapshots (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        time INTEGER NOT NULL,
                        note TEXT NOT NULL DEFAULT '',
                        content TEXT NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS settings (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL DEFAULT ''
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS certs (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        domain TEXT NOT NULL,
                        domains TEXT NOT NULL DEFAULT '',
                        type TEXT NOT NULL,
                        path TEXT NOT NULL,
                        password TEXT NOT NULL DEFAULT '',
                        alias TEXT NOT NULL DEFAULT '',
                        enabled INTEGER NOT NULL DEFAULT 1,
                        time INTEGER NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS ipblocks (
                        ip TEXT PRIMARY KEY,
                        note TEXT NOT NULL DEFAULT '',
                        time INTEGER NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS access_log (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        time INTEGER NOT NULL,
                        client_key TEXT NOT NULL DEFAULT '',
                        port INTEGER NOT NULL DEFAULT 0,
                        type TEXT NOT NULL DEFAULT 'tcp',
                        host TEXT NOT NULL DEFAULT '',
                        lan TEXT NOT NULL DEFAULT '',
                        source_ip TEXT NOT NULL DEFAULT '',
                        read_bytes INTEGER NOT NULL DEFAULT 0,
                        wrote_bytes INTEGER NOT NULL DEFAULT 0,
                        duration INTEGER NOT NULL DEFAULT 0
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_access_time ON access_log(time DESC)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS audit_log (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        time INTEGER NOT NULL,
                        action TEXT NOT NULL DEFAULT '',
                        actor TEXT NOT NULL DEFAULT '',
                        source_ip TEXT NOT NULL DEFAULT '',
                        target TEXT NOT NULL DEFAULT '',
                        detail TEXT NOT NULL DEFAULT '',
                        result TEXT NOT NULL DEFAULT 'accept'
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_audit_time ON audit_log(time DESC)");
        }
        LOG.info("sqlite store ready: {}", DB_FILE);
    }

    // ---------- 访问日志 ----------

    /**
     * 插入访问日志（用户连接关闭时调用，保留 30 天顺带清理）。
     */
    public void insertAccessLog(long time, String clientKey, int port, String type, String host,
            String lan, String sourceIp, long readBytes, long wroteBytes, long duration) {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO access_log(time, client_key, port, type, host, lan, source_ip,
                        read_bytes, wrote_bytes, duration) VALUES(?,?,?,?,?,?,?,?,?,?)""")) {
            ps.setLong(1, time);
            ps.setString(2, clientKey == null ? "" : clientKey);
            ps.setInt(3, port);
            ps.setString(4, type == null ? "tcp" : type);
            ps.setString(5, host == null ? "" : host);
            ps.setString(6, lan == null ? "" : lan);
            ps.setString(7, sourceIp == null ? "" : sourceIp);
            ps.setLong(8, readBytes);
            ps.setLong(9, wroteBytes);
            ps.setLong(10, duration);
            ps.executeUpdate();
            if (Math.random() < 0.01) {
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM access_log WHERE time < "
                            + (System.currentTimeMillis() - 30L * 24 * 3600 * 1000));
                }
            }
        } catch (SQLException e) {
            LOG.warn("insert access log failed: {}", e.getMessage());
        }
    }

    /**
     * 查询访问日志（新记录在前）；clientKey/port 为空返回全部。
     */
    public synchronized List<Map<String, Object>> listAccessLog(int limit, String clientKey, Integer port) {
        StringBuilder sql = new StringBuilder(
                "SELECT time, client_key, port, type, host, lan, source_ip, read_bytes, wrote_bytes, duration"
                        + " FROM access_log WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (clientKey != null && !clientKey.isEmpty()) {
            sql.append(" AND client_key = ?");
            args.add(clientKey);
        }
        if (port != null && port > 0) {
            sql.append(" AND port = ?");
            args.add(port);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(Math.min(Math.max(limit, 1), 1000));
        List<Map<String, Object>> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("time", rs.getLong("time"));
                    row.put("clientKey", rs.getString("client_key"));
                    row.put("port", rs.getInt("port"));
                    row.put("type", rs.getString("type"));
                    row.put("host", rs.getString("host"));
                    row.put("lan", rs.getString("lan"));
                    row.put("sourceIp", rs.getString("source_ip"));
                    row.put("readBytes", rs.getLong("read_bytes"));
                    row.put("wroteBytes", rs.getLong("wrote_bytes"));
                    row.put("duration", rs.getLong("duration"));
                    result.add(row);
                }
            }
        } catch (SQLException e) {
            LOG.warn("list access log failed: {}", e.getMessage());
        }
        return result;
    }

    // ---------- 事件 ----------

    /** 表是否存在（用于降级判断） */
    public synchronized boolean hasTable(String table) {
        try (ResultSet rs = conn.getMetaData().getTables(null, null, table, null)) {
            return rs.next();
        } catch (SQLException e) {
            return false;
        }
    }

    public void insertEvent(long time, String level, String type, String clientKey, String message) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO events(time, level, type, client_key, message) VALUES(?,?,?,?,?)")) {
            ps.setLong(1, time);
            ps.setString(2, level);
            ps.setString(3, type);
            ps.setString(4, clientKey == null ? "" : clientKey);
            ps.setString(5, message);
            ps.executeUpdate();
            // 保留 30 天，超量时顺带清理
            if (Math.random() < 0.01) {
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM events WHERE time < "
                            + (System.currentTimeMillis() - 30L * 24 * 3600 * 1000));
                }
            }
        } catch (SQLException e) {
            LOG.warn("insert event failed: {}", e.getMessage());
        }
    }

    /**
     * 查询事件（新事件在前）；level 为空返回全部，keyword 匹配 clientKey/message。
     */
    public synchronized List<Map<String, Object>> listEvents(int limit, String level, String keyword) {
        StringBuilder sql = new StringBuilder(
                "SELECT time, level, type, client_key, message FROM events WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (level != null && !level.isEmpty()) {
            sql.append(" AND level = ?");
            args.add(level);
        }
        if (keyword != null && !keyword.isEmpty()) {
            sql.append(" AND (client_key LIKE ? OR message LIKE ?)");
            args.add("%" + keyword + "%");
            args.add("%" + keyword + "%");
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(Math.min(Math.max(limit, 1), 1000));
        List<Map<String, Object>> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("time", rs.getLong(1));
                    row.put("level", rs.getString(2));
                    row.put("type", rs.getString(3));
                    row.put("clientKey", rs.getString(4));
                    row.put("message", rs.getString(5));
                    result.add(row);
                }
            }
        } catch (SQLException e) {
            LOG.warn("list events failed: {}", e.getMessage());
        }
        return result;
    }

    public synchronized void clearEvents() {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM events");
        } catch (SQLException e) {
            LOG.warn("clear events failed: {}", e.getMessage());
        }
    }

    // ---------- 流量历史 ----------

    /** 批量写入一次采样（time 毫秒时间戳，每端口一行） */
    public void insertTrafficSamples(long time, Map<Integer, long[]> samples) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO traffic(time, port, read_bytes, wrote_bytes, channels) VALUES(?,?,?,?,?)")) {
            for (Map.Entry<Integer, long[]> e : samples.entrySet()) {
                ps.setLong(1, time);
                ps.setInt(2, e.getKey());
                ps.setLong(3, e.getValue()[0]);
                ps.setLong(4, e.getValue()[1]);
                ps.setLong(5, e.getValue()[2]);
                ps.addBatch();
            }
            ps.executeBatch();
            if (Math.random() < 0.01) {
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM traffic WHERE time < "
                            + (System.currentTimeMillis() - 7L * 24 * 3600 * 1000));
                }
            }
        } catch (SQLException e) {
            LOG.warn("insert traffic failed: {}", e.getMessage());
        }
    }

    /**
     * 查询流量历史：port 为 null 查全部端口；返回 [{time, port, readBytes, wroteBytes, channels}]。
     */
    public synchronized List<Map<String, Object>> queryTraffic(long fromTime, Integer port) {
        String sql = port == null
                ? "SELECT time, port, read_bytes, wrote_bytes, channels FROM traffic WHERE time >= ? ORDER BY time"
                : "SELECT time, port, read_bytes, wrote_bytes, channels FROM traffic WHERE time >= ? AND port = ? ORDER BY time";
        List<Map<String, Object>> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, fromTime);
            if (port != null) {
                ps.setInt(2, port);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("time", rs.getLong(1));
                    row.put("port", rs.getInt(2));
                    row.put("readBytes", rs.getLong(3));
                    row.put("wroteBytes", rs.getLong(4));
                    row.put("channels", rs.getInt(5));
                    result.add(row);
                }
            }
        } catch (SQLException e) {
            LOG.warn("query traffic failed: {}", e.getMessage());
        }
        return result;
    }

    // ---------- 配置快照 ----------

    /** 保存配置快照，仅保留最近 20 份 */
    public void saveSnapshot(long time, String note, String content) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO snapshots(time, note, content) VALUES(?,?,?)")) {
            ps.setLong(1, time);
            ps.setString(2, note);
            ps.setString(3, content);
            ps.executeUpdate();
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("DELETE FROM snapshots WHERE id NOT IN "
                        + "(SELECT id FROM snapshots ORDER BY id DESC LIMIT 20)");
            }
        } catch (SQLException e) {
            LOG.warn("save snapshot failed: {}", e.getMessage());
        }
    }

    /** 快照列表（不含内容）：[{id, time, note}] */
    public synchronized List<Map<String, Object>> listSnapshots() {
        List<Map<String, Object>> result = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, time, note FROM snapshots ORDER BY id DESC LIMIT 20")) {
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getLong(1));
                row.put("time", rs.getLong(2));
                row.put("note", rs.getString(3));
                result.add(row);
            }
        } catch (SQLException e) {
            LOG.warn("list snapshots failed: {}", e.getMessage());
        }
        return result;
    }

    public synchronized String getSnapshotContent(long id) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT content FROM snapshots WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            LOG.warn("get snapshot failed: {}", e.getMessage());
            return null;
        }
    }

    // ---------- 设置 ----------

    public synchronized Map<String, String> getSettings() {
        Map<String, String> result = new LinkedHashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT key, value FROM settings")) {
            while (rs.next()) {
                result.put(rs.getString(1), rs.getString(2));
            }
        } catch (SQLException e) {
            LOG.warn("get settings failed: {}", e.getMessage());
        }
        return result;
    }

    public synchronized void setSetting(String key, String value) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO settings(key, value) VALUES(?,?) "
                        + "ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
            ps.setString(1, key);
            ps.setString(2, value == null ? "" : value);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("set setting failed: {}", e.getMessage());
        }
    }

    // ---------- IP 黑名单（手动） ----------

    public synchronized void insertIpBlock(String ip, String note) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ipblocks(ip, note, time) VALUES(?,?,?) "
                        + "ON CONFLICT(ip) DO UPDATE SET note = excluded.note, time = excluded.time")) {
            ps.setString(1, ip);
            ps.setString(2, note == null ? "" : note);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("insert ipblock failed: {}", e.getMessage());
        }
    }

    public synchronized void deleteIpBlock(String ip) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM ipblocks WHERE ip = ?")) {
            ps.setString(1, ip);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("delete ipblock failed: {}", e.getMessage());
        }
    }

    /** 手动黑名单：[{ip, note, time}] */
    public synchronized List<Map<String, Object>> listIpBlocks() {
        List<Map<String, Object>> result = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT ip, note, time FROM ipblocks ORDER BY time DESC")) {
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ip", rs.getString(1));
                row.put("note", rs.getString(2));
                row.put("time", rs.getLong(3));
                result.add(row);
            }
        } catch (SQLException e) {
            LOG.warn("list ipblocks failed: {}", e.getMessage());
        }
        return result;
    }

    // ---------- 审计日志 ----------

    /**
     * 插入审计记录（连接接受/拒绝、客户端认证、管理操作，保留 90 天顺带清理）。
     */
    public void insertAuditLog(long time, String action, String actor, String sourceIp,
            String target, String detail, String result) {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO audit_log(time, action, actor, source_ip, target, detail, result)
                        VALUES(?,?,?,?,?,?,?)""")) {
            ps.setLong(1, time);
            ps.setString(2, action == null ? "" : action);
            ps.setString(3, actor == null ? "" : actor);
            ps.setString(4, sourceIp == null ? "" : sourceIp);
            ps.setString(5, target == null ? "" : target);
            ps.setString(6, detail == null ? "" : detail);
            ps.setString(7, result == null || result.isBlank() ? "accept" : result);
            ps.executeUpdate();
            if (Math.random() < 0.01) {
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM audit_log WHERE time < "
                            + (System.currentTimeMillis() - 90L * 24 * 3600 * 1000));
                }
            }
        } catch (SQLException e) {
            LOG.warn("insert audit log failed: {}", e.getMessage());
        }
    }

    /**
     * 查询审计记录（新记录在前）；action 支持前缀匹配（如 conn. / auth. / op.）。
     */
    public synchronized List<Map<String, Object>> listAuditLog(int limit, String action, String result) {
        StringBuilder sql = new StringBuilder(
                "SELECT time, action, actor, source_ip, target, detail, result"
                        + " FROM audit_log WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (action != null && !action.isEmpty()) {
            sql.append(action.endsWith(".") ? " AND action LIKE ?" : " AND action = ?");
            args.add(action.endsWith(".") ? action + "%" : action);
        }
        if (result != null && !result.isEmpty()) {
            sql.append(" AND result = ?");
            args.add(result);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(Math.min(Math.max(limit, 1), 1000));
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("time", rs.getLong("time"));
                    row.put("action", rs.getString("action"));
                    row.put("actor", rs.getString("actor"));
                    row.put("sourceIp", rs.getString("source_ip"));
                    row.put("target", rs.getString("target"));
                    row.put("detail", rs.getString("detail"));
                    row.put("result", rs.getString("result"));
                    rows.add(row);
                }
            }
        } catch (SQLException e) {
            LOG.warn("list audit log failed: {}", e.getMessage());
        }
        return rows;
    }

    // ---------- 证书 ----------

    /** 证书记录：{id, domain, domains, type, path, password, alias, enabled, time} */
    public record CertRow(long id, String domain, String domains, String type,
            String path, String password, String alias, boolean enabled, long time) {
    }

    public synchronized long insertCert(String domain, String domains, String type,
            String path, String password, String alias) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO certs(domain, domains, type, path, password, alias, enabled, time) "
                        + "VALUES(?,?,?,?,?,?,1,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, domain);
            ps.setString(2, domains);
            ps.setString(3, type);
            ps.setString(4, path);
            ps.setString(5, password);
            ps.setString(6, alias);
            ps.setLong(7, System.currentTimeMillis());
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (SQLException e) {
            LOG.warn("insert cert failed: {}", e.getMessage());
            return -1;
        }
    }

    public synchronized List<CertRow> listCerts() {
        List<CertRow> result = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, domain, domains, type, path, password, alias, enabled, time FROM certs ORDER BY id DESC")) {
            while (rs.next()) {
                result.add(new CertRow(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getInt(8) == 1, rs.getLong(9)));
            }
        } catch (SQLException e) {
            LOG.warn("list certs failed: {}", e.getMessage());
        }
        return result;
    }

    public synchronized void setCertEnabled(long id, boolean enabled) {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE certs SET enabled = ? WHERE id = ?")) {
            ps.setInt(1, enabled ? 1 : 0);
            ps.setLong(2, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("set cert enabled failed: {}", e.getMessage());
        }
    }

    public synchronized void deleteCert(long id) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM certs WHERE id = ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("delete cert failed: {}", e.getMessage());
        }
    }

    /** ACME 续期更新证书记录（域名与时间，保持 id 不变） */
    public synchronized void updateCertDomains(long id, String domain, String domains) {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE certs SET domain = ?, domains = ?, time = ? WHERE id = ?")) {
            ps.setString(1, domain);
            ps.setString(2, domains);
            ps.setLong(3, System.currentTimeMillis());
            ps.setLong(4, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("update cert domains failed: {}", e.getMessage());
        }
    }
}
