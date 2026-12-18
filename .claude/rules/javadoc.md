---
paths:
  - "**/*.java"
---

# JavaDoc

**JavaDoc Requirements:**
- ALL non-private members (public, protected, package-private) of production code — everything under `src/main` — MUST have complete JavaDoc in **English**
- Test code: a test class and its helpers are documented. A test method follows what is customary in the class it stands in — JavaDoc where its name and its body do not already say what is set up and what has to come out, none where they do
- Private members: JavaDoc optional but recommended for complex logic
- JavaDoc MUST be self-contained: never reference proposals, plan steps, ticket numbers, or conversation context (e.g., "will be added in step C4", "created in ticket #123"). A reader must understand the comment without any external context. Describe what the code *is* and *does*, not what *changed* or *will change*.

**Class-Level Documentation:**
- Purpose and responsibility
- Key features (bullet list with `<ul><li>`)
- Architectural notes (patterns used, design decisions)
- Thread safety guarantees
- Relationship to parent/child classes

**Method-Level Documentation:**
- Purpose (what the method does, not how)
- All parameters with validation rules (`@param`)
- Return value semantics (`@return`)
- All exceptions with conditions (`@throws`)
- Thread safety if method-specific
- For interface methods: which capability/interface it belongs to

**Template Methods:**
- Document subclass responsibilities clearly
- Specify contract (what must be implemented/extended)
- Provide examples for complex patterns

**Example:**
```java
/**
 * Sends a message to the topic.
 * <p>
 * This method may block while the topic cannot take the message, and returns once
 * it has taken it.
 * <p>
 * <strong>Thread Safety:</strong> This method is thread-safe and can be called
 * concurrently by multiple threads.
 *
 * @param message The message to send (must not be null).
 * @throws InterruptedException if interrupted while waiting for internal resources.
 * @throws NullPointerException if message is null.
 */
void send(T message) throws InterruptedException;
```
