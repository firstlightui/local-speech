<?php

namespace FirstlightUI\Speech;

use Illuminate\Support\ServiceProvider;

final class SpeechServiceProvider extends ServiceProvider
{
    public function register(): void
    {
        $this->app->singleton(Speech::class);
    }

    public function boot(): void
    {
        if ($this->app->runningInConsole()) {
            $this->commands([Commands\RecognitionQuery::class]);
        }
    }
}
