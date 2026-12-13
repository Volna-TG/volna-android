package app.volna;
import java.io.*;
import java.util.*;
import java.net.*;
public class AuditBench {
 static volatile int sink;
 static class Mock extends Socket {
   final OutputStream pipe=new OutputStream(){
    public void write(int a) {sink^=a;}
    public void write(byte[] data,int pos,int len) { if(len>0) sink^=data[pos+len-1]; }
   };
   public OutputStream getOutputStream(){return pipe;}
   public InputStream getInputStream(){return new ByteArrayInputStream(new byte[0]);}
 }
 public static void main(String[] args) throws Exception {
   byte[] key=new byte[32],iv=new byte[16];
   NativeCrypto.Stream dec=new NativeCrypto.Stream(key,iv),enc=new NativeCrypto.Stream(key,iv);
   RawWebSocket ws=new RawWebSocket(new Mock());
   for(int len: new int[]{64,1100,4500,16384}) {
     int n=64*1024*1024/Math.max(len,1024);
     byte[] buffer=new byte[len];
     long[] samples=new long[9];
     for(int round=-2;round<samples.length;round++) {
       long start=System.nanoTime();
       for(int x=0;x<n;x++){
         NativeCrypto.transcodeBuffer(dec,enc,buffer,len,null);
         ws.send(buffer);
       }
       if(round>=0)samples[round]=System.nanoTime()-start;
     }
     Arrays.sort(samples);
     System.out.printf("%d bytes, median %.0f ns/chunk, %.1f MiB/s%n",len,samples[4]/(double)n, len*(double)n*1e9/1048576/samples[4]);
   }
   enc.close();dec.close();
 }
}
