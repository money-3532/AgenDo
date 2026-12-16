package agendo.user.service;

public interface VerificationDelivery {
    enum Channel {
        EMAIL("email"), SMS("phone");

        private final String field;
        Channel(String field) { this.field = field; }
        public String field() { return field; }
    }

    boolean available(Channel channel);
    void enqueue(Channel channel, String contact, String purpose, String code);
}
