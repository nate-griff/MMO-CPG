package dev.nategriff.mmocpg;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The mod's id and logger, for code that runs on either side. */
public final class Log {
    public static final String MOD_ID = "mmocpg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private Log() {}
}
