package android.os;

/** Working stand-in, so unit tests can run the video library's clip store. */
public class ConditionVariable {
    private boolean open;

    public ConditionVariable() {}
    public ConditionVariable(boolean open) { this.open = open; }
    public synchronized void open() { open = true; notifyAll(); }
    public synchronized void close() { open = false; }
    public synchronized void block() {
        while (!open) {
            try { wait(); } catch (InterruptedException ignored) { }
        }
    }
}
