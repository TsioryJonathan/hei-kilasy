package hei.school;

/**
 * Sends a text message. The grading code only knows this interface: to change SMS provider,
 * write another implementation, without touching the grading.
 *
 * An implementation signals a failure by throwing an exception.
 */
public interface SmsSender {

    void send(String phone, String text);
}
