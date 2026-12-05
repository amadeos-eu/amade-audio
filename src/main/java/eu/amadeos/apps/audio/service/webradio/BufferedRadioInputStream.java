package eu.amadeos.apps.audio.service.webradio;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cushions a network stream: the downloader pushes chunks, the decoder reads them once a pre-buffer has
 * arrived. Counted in bytes, not chunks: a network read returns anything from a few bytes to a few KB, so a
 * count of chunks says little about how many seconds of sound are waiting. When the buffer runs dry, the
 * reader waits for the whole pre-buffer again: one clear pause instead of sound that stutters for as long as
 * the line is slow. Ported from dz-radio.
 */
public final class BufferedRadioInputStream extends InputStream {
    /** Room for some 50 s of a 320 kbit/s stream, two minutes of 128 kbit/s. */
    static final int CAPACITY = 2 * 1024 * 1024;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition arrived = lock.newCondition();
    private final Condition taken = lock.newCondition();
    private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
    private final int capacity;
    private volatile int prebufferBytes;
    private volatile int buffered;
    private volatile int underruns;
    private byte[] current;
    private int index;
    private volatile boolean finished;
    private volatile boolean closed;
    private volatile boolean prebuffering = true;

    public BufferedRadioInputStream(int prebufferBytes) {
        this(prebufferBytes, CAPACITY);
    }

    BufferedRadioInputStream(int prebufferBytes, int capacity) {
        this.capacity = capacity;
        this.prebufferBytes = clampPrebuffer(prebufferBytes, capacity);
    }

    /** How much must be waiting before playback starts or goes on after the buffer ran dry. */
    public void setPrebufferBytes(int bytes) {
        prebufferBytes = clampPrebuffer(bytes, capacity);
        signal(arrived);
    }

    private static int clampPrebuffer(int bytes, int capacity) {
        return Math.max(1, Math.min(bytes, capacity / 2));
    }

    // --8<-- [start:push]
    /** Adds a chunk; waits up to 5 s while the buffer is full. False if closed or still full. */
    public boolean push(byte[] chunk) {
        if (closed) return false;
        lock.lock();
        try {
            long wait = TimeUnit.SECONDS.toNanos(5);
            while (!closed && buffered > 0 && buffered + chunk.length > capacity) {
                if (wait <= 0) return false;
                wait = taken.awaitNanos(wait);
            }
            if (closed) return false;
            chunks.addLast(chunk);
            buffered += chunk.length;
            arrived.signalAll();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            lock.unlock();
        }
    }
    // --8<-- [end:push]

    /** No more chunks will come: the reader gets the end of the stream once the buffer is empty. */
    public void markFinished() {
        finished = true;
        signal(arrived);
    }

    /**
     * Fill level 0..1 for the BUF bar: full at twice the pre-buffer, so the bar shows how much cushion there
     * is rather than how much of the (large) capacity is used.
     */
    public double fillLevel() {
        return Math.min(1.0, buffered / (2.0 * prebufferBytes));
    }

    /** Bytes waiting for the decoder. */
    public int bufferedBytes() {
        return buffered;
    }

    /** How often the buffer ran dry while playing. */
    public int underruns() {
        return underruns;
    }

    public boolean isClosed() {
        return closed;
    }

    public boolean isPrebuffering() {
        return prebuffering;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n <= 0 ? -1 : one[0] & 0xFF;
    }

    // --8<-- [start:read]
    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("Stream closed");
        if (len == 0) return 0;
        if (current == null || index >= current.length) {
            current = null;
            index = 0;
            lock.lock();
            try {
                if (prebuffering) awaitPrebuffer();
                while (chunks.isEmpty()) {
                    if (closed || finished) return -1;
                    // Ran dry: wait for a full cushion again rather than playing every scrap as it trickles in.
                    underruns++;
                    prebuffering = true;
                    awaitPrebuffer();
                }
                current = chunks.pollFirst();
                buffered -= current.length;
                taken.signalAll();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while buffering", e);
            } finally {
                lock.unlock();
            }
        }
        int n = Math.min(len, current.length - index);
        System.arraycopy(current, index, b, off, n);
        index += n;
        return n;
    }

    private void awaitPrebuffer() throws InterruptedException {
        while (buffered < prebufferBytes && !finished && !closed) arrived.await(100, TimeUnit.MILLISECONDS);
        prebuffering = false;
    }
    // --8<-- [end:read]

    @Override
    public int available() {
        int n = current == null ? 0 : current.length - index;
        return n > 0 ? n : (buffered == 0 ? 0 : 1);
    }

    @Override
    public void close() {
        closed = true;
        lock.lock();
        try {
            chunks.clear();
            buffered = 0;
            arrived.signalAll();
            taken.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void signal(Condition condition) {
        lock.lock();
        try {
            condition.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
