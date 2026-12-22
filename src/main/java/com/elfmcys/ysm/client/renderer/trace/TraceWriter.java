package com.elfmcys.ysm.client.renderer.trace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.locks.LockSupport;

final class TraceWriter extends Thread {
    private static volatile boolean running;
    private final Path path;
    private final RenderTrace.Span[] rows = new RenderTrace.Span[16384];
    private long tail, dropped, peak;
    private volatile long head;
    private volatile boolean done;
    volatile boolean failed;

    TraceWriter(Path path) {
        super("YSM render trace");
        this.path = path;
        setDaemon(true);
        for (int i = 0; i < rows.length; i++)
            rows[i] = new RenderTrace.Span();
        running = true;
    }

    static boolean busy() {
        return running;
    }

    RenderTrace.Span reserve(boolean suppressed) {
        long used = tail - head;
        if (suppressed || used == rows.length) {
            dropped++;
            return null;
        }
        peak = Math.max(peak, used + 1);
        return rows[(int)(tail++ % rows.length)];
    }

    void finish() {
        done = true;
    }

    @Override
    public void run() {
        try (var out = Files.newBufferedWriter(path, StandardOpenOption.CREATE_NEW)) {
            out.write("session,mode,connection,context,frame,outside,call,parentCall,id,parent,stage,kind,variant,"
                + "pass,width,height,input,output,x,y,w,h,program,draws,source,resource,job,bytes,reason,cpuStart,"
                + "cpuEnd,gpuStart,gpuEnd,collected,status,format,fbo,inputs,input0,input1,input2,input3,input4,input5,"
                + "input6,input7,input8,vertices,budget,item\n");
            while (!done || head < tail) {
                var row = rows[(int)(head % rows.length)];
                if (!row.ready) {
                    LockSupport.parkNanos(2_000_000);
                    continue;
                }
                out.write(row.csv());
                out.newLine();
                row.ready = false;
                head++;
            }
            out.write("# dropped=" + dropped + " peak=" + peak + "\n");
        } catch (IOException | RuntimeException failure) {
            failed = true;
            System.err.println("YSM render trace output failed: " + failure.getClass().getSimpleName());
        } finally {
            running = false;
        }
    }
}
