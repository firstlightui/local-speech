<?php

namespace FirstlightUI\Speech\Events;

use Illuminate\Foundation\Events\Dispatchable;
use Native\Mobile\Events\Contracts\DispatchableFromNative;

final class PartialTranscript implements DispatchableFromNative
{
    use Dispatchable;

    public function __construct(public string $id, public string $text) {}
}
