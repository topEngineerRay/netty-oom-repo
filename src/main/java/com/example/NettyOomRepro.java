package com.example;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reproduces the BuddyChunk direct memory OOM in Netty 4.2.16 / 4.1.136.
 *
 * Root cause: SIZE_CLASSES tops out at 16896 bytes, so all allocations above
 * ~16KB route to BuddyChunk via ConcurrentSkipListChunkCache. When the cache
 * exceeds CHUNK_REUSE_QUEUE entries, offerChunk() calls markToDeallocate() on
 * a BuddyChunk that still has live buffer references — freeing native memory
 * while live AdaptiveByteBufs still point into it.
 *
 * The trigger requires filling the ConcurrentSkipListChunkCache past
 * CHUNK_REUSE_QUEUE = max(2, cpus*2). Each BuddyChunk is 8MB; we need many
 * threads each cycling their own magazine to produce excess chunks simultaneously.
 *
 * Run with: -XX:MaxDirectMemorySize=256m
 */
public class NettyOomRepro {

    // Must be above 16896 to route to BuddyChunk
    private static final int BUF_SIZE = 1024 * 1024; // 1MB — large enough to create many chunks fast
    private static final int THREADS = 32;
    private static final int ITERS_PER_THREAD = 5_000;
    private static final int HOLD = 16; // buffers held simultaneously per thread

    public static void main(String[] args) throws Exception {
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;

        System.out.println("Netty: " + io.netty.util.Version.identify()
                .get("netty-buffer").artifactVersion());
        System.out.printf("Threads=%d  bufSize=%dKB  hold=%d  iters=%d%n",
                THREADS, BUF_SIZE / 1024, HOLD, ITERS_PER_THREAD);
        System.out.println("Expecting OutOfMemoryError on direct memory...");

        AtomicLong errors = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);

        for (int t = 0; t < THREADS; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    List<ByteBuf> live = new ArrayList<>(HOLD);
                    for (int i = 0; i < ITERS_PER_THREAD; i++) {
                        live.add(alloc.directBuffer(BUF_SIZE).writeZero(BUF_SIZE));
                        if (live.size() == HOLD) {
                            for (ByteBuf b : live) b.release();
                            live.clear();
                        }
                    }
                    for (ByteBuf b : live) b.release();
                } catch (OutOfMemoryError e) {
                    System.out.println("OOM: " + e.getMessage());
                    errors.incrementAndGet();
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await();
        pool.shutdown();

        if (errors.get() > 0) {
            System.out.println("REPRODUCED: " + errors.get() + " thread(s) hit OOM");
        } else {
            System.out.println("No OOM observed — try increasing THREADS or BUF_SIZE");
        }
    }
}
