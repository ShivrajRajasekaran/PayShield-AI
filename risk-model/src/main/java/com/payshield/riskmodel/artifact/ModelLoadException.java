package com.payshield.riskmodel.artifact;

/** The artifact is missing, tampered with, incompatible or unreadable. Callers fall back; they never crash on it. */
public class ModelLoadException extends Exception {
    public ModelLoadException(String message, Throwable cause) { super(message, cause); }
}
