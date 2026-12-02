package com.flavors.exception;

public class DuplicateBranchException extends RuntimeException {

    public DuplicateBranchException() {
        super("You already have a branch with this name and location.");
    }
}
