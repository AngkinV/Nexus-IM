package com.nexus.chat.repository.agent;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.service.MessageAuthorPreviewResolver;
import com.nexus.chat.service.agent.workbench.WorkbenchException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

/** New fixed-boundary reader only. Never validates a trusted watermark against
 * today's max(id); the old AgentMessageReader/MessageCursor remains unchanged. */
@Repository
public class WorkbenchMessageQueryRepository {
    public record Fact(long id,long chatId,Long senderId,String senderName,String type,
            LocalDateTime createdAt,long contentRevision,long messageRevision,boolean recalled,
            boolean hasBody,long totalBytes,String bodySha256,byte[] body,ActorRef author,String authorDisplayName) {
        /** A NULL sender is an AGENT fact only after the existing M3 authority resolves it. */
        public ActorRef requireAuthor(){
            if(author==null||author.type()==ActorRef.Type.USER&&!author.isUser(senderId)
                    ||author.type()==ActorRef.Type.AGENT&&(senderId!=null||senderName!=null
                    ||authorDisplayName==null||authorDisplayName.isBlank()||authorDisplayName.length()>1024))
                throw WorkbenchException.fail("source_changed");
            return author;
        }
    }
    private final JdbcTemplate jdbc;
    private final MessageAuthorPreviewResolver authors;
    public WorkbenchMessageQueryRepository(JdbcTemplate jdbc,MessageAuthorPreviewResolver authors){this.jdbc=jdbc;this.authors=authors;}
    private static final String META="m.id,m.chat_id,m.sender_id,u.username AS sender_name,m.message_type,m.created_at,m.content_revision,COALESCE(m.revision,0) AS message_revision,COALESCE(m.is_recalled,FALSE) AS recalled,(m.content IS NOT NULL) AS has_body,COALESCE(OCTET_LENGTH(m.content),0) AS total_bytes,SHA2(CAST(m.content AS BINARY),256) AS body_sha256";
    public List<Fact> page(long chat,long watermark,LocalDateTime from,LocalDateTime to,LocalDateTime afterTime,Long afterId,int limit){
        return trusted(jdbc.query("SELECT "+META+",CAST(m.content AS BINARY) AS body FROM messages m LEFT JOIN users u ON u.id=m.sender_id WHERE m.chat_id=? AND m.id<=? AND (? IS NULL OR m.created_at>=?) AND (? IS NULL OR m.created_at<?) AND m.created_at IS NOT NULL AND COALESCE(m.is_recalled,FALSE)=FALSE AND m.message_type IN ('text','emoji') AND m.content IS NOT NULL AND (? IS NULL OR m.created_at<? OR (m.created_at=? AND m.id<?)) ORDER BY m.created_at DESC,m.id DESC LIMIT ?",(rs,n)->fact(rs,true),chat,watermark,from,from,to,to,afterTime,afterTime,afterTime,afterId,limit));
    }
    public Fact message(long chat,long message,long watermark,LocalDateTime from,LocalDateTime to,boolean body){
        var rows=jdbc.query("SELECT "+META+(body?",CAST(m.content AS BINARY) AS body":"")+" FROM messages m LEFT JOIN users u ON u.id=m.sender_id WHERE m.chat_id=? AND m.id=? AND m.id<=? AND (? IS NULL OR m.created_at>=?) AND (? IS NULL OR m.created_at<?)",(rs,n)->fact(rs,body),chat,message,watermark,from,from,to,to);
        return rows.size()==1?trusted(rows).get(0):null;
    }
    public List<Fact> scan(long chat,long watermark,LocalDateTime from,LocalDateTime to,long afterId,int limit){
        return trusted(jdbc.query("SELECT "+META+" FROM messages m LEFT JOIN users u ON u.id=m.sender_id WHERE m.chat_id=? AND m.id>? AND m.id<=? AND (? IS NULL OR m.created_at>=?) AND (? IS NULL OR m.created_at<?) ORDER BY m.id ASC LIMIT ?",(rs,n)->fact(rs,false),chat,afterId,watermark,from,from,to,to,limit));
    }
    /** P-only metadata batch under its already-held chat-version gates; never reads body bytes. */
    public List<Fact> projectionSourceMetadata(long chat,List<Long> ids){
        if(chat<1||ids==null||ids.isEmpty()||ids.size()>64||ids.stream().anyMatch(id->id==null||id<1)||ids.stream().distinct().count()!=ids.size())throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("source_changed");
        String marks=String.join(",",java.util.Collections.nCopies(ids.size(),"?"));List<Object> args=new java.util.ArrayList<>();args.add(chat);args.addAll(ids);
        return trusted(jdbc.query("SELECT "+META+" FROM messages m LEFT JOIN users u ON u.id=m.sender_id WHERE m.chat_id=? AND m.id IN ("+marks+") ORDER BY m.id",(rs,n)->fact(rs,false),args.toArray()));
    }
    private static Fact fact(ResultSet r,boolean body)throws SQLException {
        long sender=r.getLong("sender_id");Long senderId=r.wasNull()?null:sender;
        var time=r.getTimestamp("created_at");return new Fact(r.getLong("id"),r.getLong("chat_id"),senderId,r.getString("sender_name"),r.getString("message_type"),time==null?null:time.toLocalDateTime(),r.getLong("content_revision"),r.getLong("message_revision"),r.getBoolean("recalled"),r.getBoolean("has_body"),r.getLong("total_bytes"),r.getString("body_sha256"),body?r.getBytes("body"):null,null,null);
    }
    /** Reuse the M3 preview/participant authority, including its explicit feature-off branch.
     * Base SQL deliberately has no M3 table/column reference, so disabled legacy schemas stay readable. */
    private List<Fact> trusted(List<Fact> rows){
        if(rows.isEmpty())return rows;
        List<Message> messages=rows.stream().map(f->{Message m=new Message();m.setId(f.id());m.setChatId(f.chatId());m.setSenderId(f.senderId());return m;}).toList();
        java.util.Map<Long,MessageAuthorPreviewResolver.AuthorPreview> resolved;
        try{resolved=authors.resolve(messages);}
        catch(IllegalArgumentException|IllegalStateException|NullPointerException invalid){throw WorkbenchException.fail("source_changed");}
        List<Fact> result=new java.util.ArrayList<>();
        for(Fact f:rows){
            var preview=resolved.get(f.id());if(preview==null||preview.author()==null)throw WorkbenchException.fail("source_changed");
            ActorRef author=preview.author();String display=f.senderName();
            if(author.type()==ActorRef.Type.AGENT){
                if(preview.agent()==null||!author.equals(preview.agent().author())||preview.invokingUserId()==null
                        ||preview.invokingUserId()<1||preview.source()==null
                        ||preview.source().trigger()!=MessageSource.Trigger.AGENT_CONFIRMED_REPLY)throw WorkbenchException.fail("source_changed");
                display=preview.agent().displayName();
            }else if(preview.source()!=null&&(!author.isUser(preview.invokingUserId())
                    ||preview.source().trigger()!=MessageSource.Trigger.USER_SEND))throw WorkbenchException.fail("source_changed");
            Fact trusted=new Fact(f.id(),f.chatId(),f.senderId(),f.senderName(),f.type(),f.createdAt(),f.contentRevision(),f.messageRevision(),f.recalled(),f.hasBody(),f.totalBytes(),f.bodySha256(),f.body(),author,display);
            trusted.requireAuthor();result.add(trusted);
        }
        return List.copyOf(result);
    }
}
