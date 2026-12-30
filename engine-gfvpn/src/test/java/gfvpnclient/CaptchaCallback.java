package gfvpnclient;

public interface CaptchaCallback {
    void onCaptchaRequired(String url);
    void onCaptchaResolved();
    void unknown();
}
