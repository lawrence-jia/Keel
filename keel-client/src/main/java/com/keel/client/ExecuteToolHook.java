package com.keel.client;

import com.keel.hook.Call;

public interface ExecuteToolHook extends Hook<Call> {
    String name();
}
