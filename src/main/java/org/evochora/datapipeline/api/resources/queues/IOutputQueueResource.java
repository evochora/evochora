package org.evochora.datapipeline.api.resources.queues;

import org.evochora.datapipeline.api.resources.IResource;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

/**
 * Interface for queue-based resources that can accept data output.
 * This interface is designed to be a close analog to {@link java.util.concurrent.BlockingQueue},
 * offering a variety of methods for adding elements with different blocking behaviors.
 *
 * @param <T> The type of data this resource can accept.
 */
public interface IOutputQueueResource<T> extends IResource {

    /**
     * Inserts the specified element into this queue if it is possible to do so immediately without violating
     * capacity restrictions, returning {@code true} upon success and {@code false} if no space is currently
     * available. This is a non-blocking operation.
     * <p>
     * A disturbance of what lies behind the queue, such as a broker that cannot be reached, never
     * reaches the caller as an exception. Whether the call then returns {@code false} at once or
     * waits until the disturbance is over depends on the implementation, which says so.
     * <p>
     * Optional operation: a queue that holds its writers back while it is full cannot refuse an
     * element, and does not support this method.
     *
     * @param element the element to add
     * @return {@code true} if the element was added to this queue, else {@code false}
     * @throws UnsupportedOperationException if this queue cannot refuse an element
     */
    boolean offer(T element);

    /**
     * Inserts the specified element into this queue, waiting if necessary for space to become available.
     * This is a blocking operation.
     * <p>
     * <strong>Disturbance:</strong> the call returns once the queue has accepted the element. A
     * disturbance of what lies behind the queue, such as a broker that cannot be reached, is not
     * handed to the caller: the queue tries again until it succeeds, however long that takes, so
     * that the caller waits through it. The queue reports the disturbance in the log itself.
     *
     * @param element the element to add
     * @throws InterruptedException if interrupted while waiting
     */
    void put(T element) throws InterruptedException;

    /**
     * Inserts the specified element into this queue, waiting up to the specified wait time if necessary
     * for space to become available.
     * <p>
     * A disturbance of what lies behind the queue is answered with {@code false}, at the latest
     * once the wait time has elapsed, and not with an exception.
     * <p>
     * Optional operation: a queue that holds its writers back while it is full cannot give up
     * after a time, and does not support this method.
     *
     * @param element the element to add
     * @param timeout how long to wait before giving up, in units of {@code unit}
     * @param unit a {@code TimeUnit} determining how to interpret the timeout parameter
     * @return {@code true} if successful, or {@code false} if the specified waiting time elapses before space is available
     * @throws InterruptedException if interrupted while waiting
     * @throws UnsupportedOperationException if this queue cannot give up after a time
     */
    boolean offer(T element, long timeout, TimeUnit unit) throws InterruptedException;

    /**
     * Inserts all elements from the specified collection into this queue, waiting if necessary for space to become available.
     * This is a blocking operation.
     *
     * @param elements the collection of elements to add
     * @throws InterruptedException if interrupted while waiting
     */
    void putAll(Collection<T> elements) throws InterruptedException;

    /**
     * Inserts the specified elements into this queue if it is possible to do so
     * immediately without violating capacity restrictions, returning the number
     * of elements successfully added. When using a capacity-restricted queue,
     * this method is generally preferable to {@link #putAll(Collection)},
     * which may block for an non-blocking time if the queue is full.
     * <p>
     * Optional operation, as {@link #offer(Object)} is.
     *
     * @param elements the collection of elements to add
     * @return the number of elements added to the queue
     * @throws NullPointerException if the specified collection or any of its elements are null
     * @throws UnsupportedOperationException if this queue cannot refuse an element
     */
    int offerAll(Collection<T> elements);
}