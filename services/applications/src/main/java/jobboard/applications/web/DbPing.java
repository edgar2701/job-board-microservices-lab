package jobboard.applications.web;

/** One round trip to the database. Throws when the database cannot answer. */
public interface DbPing {

    void ping();
}
