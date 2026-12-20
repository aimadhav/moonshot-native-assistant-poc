package io.moonshot.realtime;

public class SleepCommandTest {
    public static void main(String[] args) {
        for (String s : new String[]{"Go to sleep.", "Alexa, please go to sleep now!",
                "Go to sleep, go to sleep", "Go back to sleep", "Thank you. Go to sleep.",
                "गो टू स्लीप", "End this call", "Could you go to sleep please?"})
            if (!SleepCommand.matches(s)) throw new AssertionError(s);
        for (String s : new String[]{"Don't go to sleep", "When should I go to sleep?",
                "Why is go to sleep broken?", "Go to sleep is a command", "Sleep", "cancel task"})
            if (SleepCommand.matches(s)) throw new AssertionError(s);
        SleepCommand c = new SleepCommand();
        if (c.append("Go", 0) || c.append("to", 200) || !c.append("sleep", 400)
                || c.append("is broken", 600)) throw new AssertionError("continuation");
        c.clear();
        if (c.append("Go to sl", 800) || !c.append("eep", 900)) throw new AssertionError("split");
        if (c.append("sleep", 4000)) throw new AssertionError("expired");
        System.out.println("Sleep command tests passed");
    }
}
