package com.glr.deenwallet.admin;

import lombok.Getter;
import lombok.Setter;

/** Admin request to activate (true) or deactivate (false) a user account. */
@Getter
@Setter
public class ToggleUserRequest {
    private boolean active;
}


