<?php

namespace FirstlightUI\Speech\Events;

use Illuminate\Foundation\Events\Dispatchable;
use Native\Mobile\Events\Contracts\DispatchableFromNative;

final class SpeechFailed implements DispatchableFromNative
{
    use Dispatchable;

    public function __construct(public string $id, public string $code, public string $message) {}
}
