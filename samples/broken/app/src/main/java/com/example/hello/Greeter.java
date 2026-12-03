package com.example.hello;

public final class Greeter {
    private Greeter() {}
    public static String greet(String version) {
        Runnable r = () -> {};
        r.run();
        return "version " + version + " (" + BuildConfig.APPLICATION_ID + ")";
    }
}
