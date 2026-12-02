package xyz.blord.connector;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** Keeps the last events so a client that reconnects does not miss chat. */
final class EventLog {
    /** To is the token name of the one a chat message is for, or null. */
    record Event(long id, long time, String type, String player, String uuid, String text, boolean bypass,
                 String to) {
    }

    /** lostChat is the id of the newest chat message that had to be thrown away, or 0. */
    record Batch(List<Event> events, long last, long lostChat) {
    }

    private static final int MAX_EVENTS = 2000;

    /** Changes on every start, so clients can tell that the ids began again. */
    final String session = UUID.randomUUID().toString();
    // chat has its own list, so a player who keeps rejoining cannot push it out
    private final ArrayDeque<Event> chat = new ArrayDeque<>();
    private final ArrayDeque<Event> other = new ArrayDeque<>();
    private long lastId;
    private long lostChat;
    private boolean closed;

    synchronized void add(String type, String player, String uuid, String text, boolean bypass, String to) {
        ArrayDeque<Event> list = type.equals("chat") ? chat : other;
        list.addLast(new Event(++lastId, System.currentTimeMillis(), type, player, uuid, text, bypass, to));
        if (list.size() > MAX_EVENTS) {
            Event dropped = list.removeFirst();
            if (list == chat) {
                lostChat = dropped.id();
            }
        }
        notifyAll();
    }

    /** Returns events after the given id, waiting for one if there are none. A negative id means from now on. */
    synchronized Batch after(long id, long waitMillis) throws InterruptedException {
        long start = id < 0 ? lastId : id;
        long end = System.nanoTime() + waitMillis * 1_000_000;
        while (lastId <= start && !closed) {
            long left = (end - System.nanoTime()) / 1_000_000;
            if (left <= 0) {
                break;
            }
            wait(left);
        }
        List<Event> list = Stream.concat(chat.stream(), other.stream()).filter(e -> e.id() > start)
                .sorted(Comparator.comparingLong(Event::id)).toList();
        return new Batch(list, Math.max(start, lastId), lostChat);
    }

    synchronized void close() {
        closed = true;
        notifyAll();
    }
}
