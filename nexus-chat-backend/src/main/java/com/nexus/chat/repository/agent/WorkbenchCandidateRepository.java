package com.nexus.chat.repository.agent;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/** Exactly two business projections per actor directory; never N+1. */
@Repository
public class WorkbenchCandidateRepository {
    public record Candidate(String type, long id, String displayName, String username, String avatarUrl,String legacyLabel) {}
    private final JdbcTemplate jdbc;
    public WorkbenchCandidateRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public List<Candidate> directory(long actor) {
        return jdbc.query("SELECT 'contact' AS kind,u.id,CASE WHEN TRIM(u.nickname)<>'' THEN u.nickname ELSE u.username END AS display_name,u.username,u.avatar_url,u.username AS legacy_label "
                + "FROM contacts ct JOIN users u ON u.id=ct.contact_user_id WHERE ct.user_id=? "
                + "UNION ALL SELECT 'group',c.id,CASE WHEN TRIM(c.name)<>'' THEN c.name ELSE NULL END,NULL,c.avatar_url,c.name "
                + "FROM chats c JOIN chat_members cm ON cm.chat_id=c.id WHERE cm.user_id=? AND c.type='group'",
                (rs,n) -> new Candidate(rs.getString("kind"),rs.getLong("id"),rs.getString("display_name"),rs.getString("username"),rs.getString("avatar_url"),rs.getString("legacy_label")), actor, actor);
    }
    public Map<Long,Long> directChats(long actor) {
        var values = jdbc.query("SELECT ct.contact_user_id,MIN(c.id) AS chat_id FROM contacts ct "
                + "JOIN chat_members owner_cm ON owner_cm.user_id=ct.user_id "
                + "JOIN chats c ON c.id=owner_cm.chat_id AND c.type='direct' "
                + "JOIN chat_members other_cm ON other_cm.chat_id=c.id AND other_cm.user_id=ct.contact_user_id "
                + "WHERE ct.user_id=? GROUP BY ct.contact_user_id", (rs,n) -> Map.entry(rs.getLong(1),rs.getLong(2)), actor);
        return values.stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue));
    }
    public Map<String,Object> cursor(String id) {
        var rows = jdbc.queryForList("SELECT *,expires_at<=NOW(3) AS expired FROM agent_scope_candidate_cursor WHERE cursor_id=?", id);
        return rows.size()==1 ? rows.get(0) : null;
    }
    public void saveCursor(String id,long actor,String queryHash,String type,int limit,String directoryVersion,
                           String lastType,int emptyRank,String name,long lastId,long now,long expires) {
        jdbc.update("INSERT INTO agent_scope_candidate_cursor(cursor_id,actor_user_id,query_hash,type,page_limit,sort_version,directory_version,last_type,last_empty_rank,last_name_key,last_id,created_at,expires_at) "
                + "VALUES(?,?,?,?,?,'cand-2',?,?,?,?,?,NOW(3),TIMESTAMPADD(SECOND,300,NOW(3)))",
                id,actor,queryHash,type,limit,directoryVersion,lastType,emptyRank,name,lastId);
    }
}
