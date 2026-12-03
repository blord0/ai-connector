package xyz.blord.connector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    /** Events after from, up to and including to, that a client never gets. */
    private record Hidden(long from, long to) {
    }

    private static final int MAX_EVENTS = 2000;

    /** Changes on every start, so clients can tell that the ids began again. */
    final String session = UUID.randomUUID().toString();
    // chat has its own list, so a player who keeps rejoining cannot push it out
    private final ArrayDeque<Event> chat = new ArrayDeque<>();
    private final ArrayDeque<Event> other = new ArrayDeque<>();
    private final Map<String, List<Hidden>> hidden = new HashMap<>();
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

    /** From now on a client gets nothing, until {@link #show}. */
    synchronized void hide(String client) {
        hidden.computeIfAbsent(client, name -> new ArrayList<>()).add(new Hidden(lastId, Long.MAX_VALUE));
    }

    /** What was hidden until now stays hidden, only new events are sent again. */
    synchronized void show(String client) {
        hidden.getOrDefault(client, List.of()).replaceAll(h ->
                h.to() == Long.MAX_VALUE ? new Hidden(h.from(), lastId) : h);
    }

    /** The token was removed, so a new one with the same name must not get what was meant for the old one. */
    synchronized void forget(String client) {
        hidden.put(client, new ArrayList<>(List.of(new Hidden(0, lastId))));
    }

    /** Leaves out what the client may not get. */
    synchronized List<Event> visible(String client, List<Event> list) {
        List<Hidden> ranges = hidden.getOrDefault(client, List.of());
        return list.stream().filter(e -> ranges.stream().noneMatch(h -> e.id() > h.from() && e.id() <= h.to())).toList();
    }

    /** True once the server is shutting down. */
    synchronized boolean closed() {
        return closed;
    }

    synchronized void close() {
        closed = true;
        notifyAll();
    }
}
