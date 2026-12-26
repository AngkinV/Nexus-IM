package com.nexus.chat.service.agent.workbench;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** One UTF-8 boundary implementation for source pages, parts and actual frames. */
public final class WorkbenchBytes {
    private WorkbenchBytes() {}
    public static String utf8(byte[] bytes,String reason){
        try{return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
        catch(CharacterCodingException e){throw WorkbenchException.fail(reason);}
    }
    public static byte[] encode(String text){
        try{var b=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text));byte[] out=new byte[b.remaining()];b.get(out);return out;}
        catch(CharacterCodingException e){throw WorkbenchException.fail("input_proof_mismatch");}
    }
    public static boolean boundary(byte[] body,long position){return position>=0&&position<=body.length&&(position==body.length||(body[(int)position]&0xc0)!=0x80);}
    public static byte[] slice(byte[] body,long start,long end){
        if(!boundary(body,start)||!boundary(body,end)||end<start)throw WorkbenchException.fail("part_cursor_invalid");
        byte[] out=Arrays.copyOfRange(body,(int)start,(int)end);utf8(out,"body_proof_invalid");return out;
    }
    public static byte[] part(byte[] body,long start,int cap){
        if(cap<1||cap>4096||!boundary(body,start)||start>=body.length)throw WorkbenchException.fail("part_cursor_invalid");
        int end=(int)Math.min(body.length,start+cap);while(end>start&&!boundary(body,end))end--;
        if(end==start)throw WorkbenchException.fail("part_zero_progress");return slice(body,start,end);
    }
}
