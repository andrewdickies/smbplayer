package com.smbplayer.tv;

import java.io.*;
import java.nio.charset.*;
import java.util.*;

/**
 * Lyrics stored inside the audio file itself: ID3v2 USLT/SYLT for MP3 and
 * Vorbis comments (LYRICS/UNSYNCEDLYRICS) for FLAC. Only the tag area at the
 * beginning of the file is read, so pictures and audio payload are skipped.
 */
final class EmbeddedLyrics {
    private static final int MAX_TAG=8*1024*1024;
    private static final int MAX_LINES=10000;
    static final class Result {
        final List<Lyrics.Line> lines;
        final boolean synced;
        Result(List<Lyrics.Line> lines,boolean synced){this.lines=lines;this.synced=synced;}
        boolean isEmpty(){return lines.isEmpty();}
    }

    static Result read(InputStream input)throws IOException{
        BufferedInputStream in=input instanceof BufferedInputStream?(BufferedInputStream)input:new BufferedInputStream(input,8192);
        byte[] head=new byte[4];
        if(!readFully(in,head,4))return null;
        if(head[0]=='I'&&head[1]=='D'&&head[2]=='3')return id3(in,head[3]);
        if(head[0]=='f'&&head[1]=='L'&&head[2]=='a'&&head[3]=='C')return flac(in);
        return null;
    }

    private static Result id3(InputStream in,byte major)throws IOException{
        byte[] rest=new byte[6];
        if(!readFully(in,rest,6))return null;
        int flags=rest[1]&0xff;
        int size=syncSafe(rest,2);
        if(size<=0||size>MAX_TAG)return null;
        byte[] tag=new byte[size];
        if(!readFully(in,tag,size))return null;
        if((flags&0x80)!=0)tag=deunsync(tag);
        List<Lyrics.Line> synced=null;
        byte[] unsynced=null;
        for(int pos=0;pos+10<=tag.length;){
            if(tag[pos]==0)break;
            String id=new String(tag,pos,4,StandardCharsets.ISO_8859_1);
            int frameSize=major>=4?syncSafe(tag,pos+4):((tag[pos+4]&0xff)<<24)|((tag[pos+5]&0xff)<<16)|((tag[pos+6]&0xff)<<8)|(tag[pos+7]&0xff);
            if(frameSize<=0||pos+10+frameSize>tag.length)break;
            if("SYLT".equals(id)&&synced==null){
                List<Lyrics.Line> lines=parseSylt(tag,pos+10,frameSize);
                if(lines!=null&&!lines.isEmpty())synced=lines;
            }else if("USLT".equals(id)&&unsynced==null){
                unsynced=Arrays.copyOfRange(tag,pos+10,pos+10+frameSize);
            }
            pos+=10+frameSize;
        }
        if(synced!=null)return new Result(synced,true);
        if(unsynced!=null){
            String text=parseUslt(unsynced);
            Result result=fromText(text);
            if(result!=null)return result;
        }
        return null;
    }

    private static List<Lyrics.Line> parseSylt(byte[] data,int off,int len){
        if(len<6)return null;
        int encoding=data[off]&0xff;
        int format=data[off+4]&0xff;
        int pos=off+6;
        int end=textEnd(data,pos,off+len,encoding);
        pos=end+terminator(encoding);
        List<Lyrics.Line> lines=new ArrayList<>();
        while(pos+4<=off+len){
            int textEnd=textEnd(data,pos,off+len,encoding);
            String text=decode(encoding,data,pos,textEnd-pos).trim();
            pos=textEnd+terminator(encoding);
            if(pos+4>off+len)break;
            long stamp=((data[pos]&0xffL)<<24)|((data[pos+1]&0xffL)<<16)|((data[pos+2]&0xffL)<<8)|(data[pos+3]&0xffL);
            pos+=4;
            if(!text.isEmpty()&&lines.size()<MAX_LINES){
                // SYLT format 1 counts MPEG frames; 1152 samples at 44.1 kHz is about 26 ms.
                long millis=format==2?stamp:stamp*26;
                lines.add(new Lyrics.Line(Math.max(0,millis),text));
            }
        }
        lines.sort(Comparator.comparingLong(line->line.millis));
        return lines;
    }

    private static String parseUslt(byte[] data){
        if(data.length<4)return "";
        int encoding=data[0]&0xff;
        int pos=4;
        int end=textEnd(data,pos,data.length,encoding);
        pos=end+terminator(encoding);
        if(pos>=data.length)return "";
        return decode(encoding,data,pos,data.length-pos).replace("\u0000","").trim();
    }

    private static Result flac(InputStream in)throws IOException{
        while(true){
            byte[] header=new byte[4];
            if(!readFully(in,header,4))return null;
            boolean last=(header[0]&0x80)!=0;
            int type=header[0]&0x7f;
            int length=((header[1]&0xff)<<16)|((header[2]&0xff)<<8)|(header[3]&0xff);
            if(type==4){
                if(length<=0||length>MAX_TAG)return null;
                byte[] comment=new byte[length];
                if(!readFully(in,comment,length))return null;
                Result result=comments(comment);
                if(result!=null&&!result.isEmpty())return result;
            }else{
                if(!skipFully(in,length))return null;
            }
            if(last)return null;
        }
    }

    private static Result comments(byte[] data){
        int pos=0;
        int vendor=littleEndian(data,pos);
        if(vendor<0||pos+4+vendor>data.length)return null;
        pos+=4+vendor;
        int count=littleEndian(data,pos);
        if(count<0)return null;
        pos+=4;
        for(int i=0;i<count&&pos+4<=data.length;i++){
            int length=littleEndian(data,pos);
            pos+=4;
            if(length<0||pos+length>data.length)break;
            String pair=new String(data,pos,length,StandardCharsets.UTF_8);
            pos+=length;
            int equals=pair.indexOf('=');
            if(equals<=0)continue;
            String key=pair.substring(0,equals).toUpperCase(Locale.ROOT);
            if(!"LYRICS".equals(key)&&!"UNSYNCEDLYRICS".equals(key)&&!"SYNCEDLYRICS".equals(key))continue;
            Result result=fromText(pair.substring(equals+1));
            if(result!=null&&!result.isEmpty())return result;
        }
        return null;
    }

    private static Result fromText(String text){
        if(text==null)return null;
        String value=text.replace("\u0000","").trim();
        if(value.isEmpty())return null;
        List<Lyrics.Line> timed=Lyrics.parse(value.getBytes(StandardCharsets.UTF_8));
        if(!timed.isEmpty())return new Result(timed,true);
        List<Lyrics.Line> plain=new ArrayList<>();
        for(String row:value.split("\\r?\\n")){
            String line=row.trim();
            if(!line.isEmpty()&&plain.size()<MAX_LINES)plain.add(new Lyrics.Line(-1,line));
        }
        return plain.isEmpty()?null:new Result(plain,false);
    }

    private static int syncSafe(byte[] data,int offset){
        return ((data[offset]&0x7f)<<21)|((data[offset+1]&0x7f)<<14)|((data[offset+2]&0x7f)<<7)|(data[offset+3]&0x7f);
    }

    private static int littleEndian(byte[] data,int offset){
        if(offset+4>data.length)return -1;
        return (data[offset]&0xff)|((data[offset+1]&0xff)<<8)|((data[offset+2]&0xff)<<16)|((data[offset+3]&0xff)<<24);
    }

    private static byte[] deunsync(byte[] data){
        ByteArrayOutputStream out=new ByteArrayOutputStream(data.length);
        for(int i=0;i<data.length;i++){
            out.write(data[i]);
            if((data[i]&0xff)==0xff&&i+1<data.length&&data[i+1]==0)i++;
        }
        return out.toByteArray();
    }

    private static int terminator(int encoding){return encoding==1||encoding==2?2:1;}

    private static int textEnd(byte[] data,int offset,int end,int encoding){
        if(encoding==1||encoding==2){
            for(int i=offset;i+1<end;i+=2)if(data[i]==0&&data[i+1]==0)return i;
        }else{
            for(int i=offset;i<end;i++)if(data[i]==0)return i;
        }
        return Math.min(end,data.length);
    }

    private static String decode(int encoding,byte[] data,int offset,int length){
        if(length<=0)return "";
        if(encoding==1)return new String(data,offset,length,StandardCharsets.UTF_16);
        if(encoding==2)return new String(data,offset,length,StandardCharsets.UTF_16BE);
        String utf8=new String(data,offset,length,StandardCharsets.UTF_8);
        if(!utf8.contains("\ufffd"))return utf8;
        return new String(data,offset,length,Charset.forName("GB18030"));
    }

    private static boolean readFully(InputStream in,byte[] buffer,int length)throws IOException{
        int total=0;
        while(total<length){
            int read=in.read(buffer,total,length-total);
            if(read<0)return false;
            total+=read;
        }
        return true;
    }

    private static boolean skipFully(InputStream in,int length)throws IOException{
        long total=0;
        while(total<length){
            long skipped=in.skip(length-total);
            if(skipped<=0){
                if(in.read()<0)return false;
                skipped=1;
            }
            total+=skipped;
        }
        return true;
    }
}
