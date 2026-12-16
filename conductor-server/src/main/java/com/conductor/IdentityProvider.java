package com.conductor;

import com.conductor.AuthGuard.AuthUser;
import com.conductor.ServerlessRegistryService.UserOption;
import java.util.List;

/** Resolve a principal and the same directory used for agent grants. */
public interface IdentityProvider {
    AuthUser resolve(String bearer);
    List<UserOption> users();
}
