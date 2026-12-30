<?php

namespace FirstlightUI\Speech\Facades;

use Illuminate\Support\Facades\Facade;

/**
 * @method static string start(?string $locale = null)
 * @method static void stop(string $id)
 */
final class Speech extends Facade
{
    protected static function getFacadeAccessor(): string
    {
        return \FirstlightUI\Speech\Speech::class;
    }
}
