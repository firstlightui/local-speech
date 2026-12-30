<?php

use FirstlightUI\Speech\Events\FinalTranscript;
use FirstlightUI\Speech\Events\PartialTranscript;
use FirstlightUI\Speech\Events\SpeechFailed;
use FirstlightUI\Speech\Facades\Speech;
use FirstlightUI\Speech\SpeechServiceProvider;
use Illuminate\Foundation\Application;
use Illuminate\Support\Facades\Facade;
use Native\Mobile\Events\Contracts\DispatchableFromNative;

require __DIR__.'/../vendor/autoload.php';

function check(bool $condition, string $message): void
{
    if (! $condition) {
        throw new LogicException($message);
    }
}

function nativephp_call(string $method, string $json): string|false
{
    global $calls, $reply;
    $payload = json_decode($json, true, flags: JSON_THROW_ON_ERROR);
    $calls[] = [$method, $payload];

    return $reply ?? json_encode(['id' => $payload['id']]);
}

$app = new Application(dirname(__DIR__));
Facade::setFacadeApplication($app);
$app->register(SpeechServiceProvider::class);
$first = Speech::start();
$next = Speech::start('fr-CA');
Speech::stop($first);
check($first !== '' && $first !== $next, 'Sessions need distinct IDs.');
check($calls === [
    ['Speech.Start', ['id' => $first]],
    ['Speech.Start', ['id' => $next, 'locale' => 'fr-CA']],
    ['Speech.Stop', ['id' => $first]],
], 'The bridge must preserve the requested locale and stop only the selected session.');

foreach ([fn () => Speech::start('en_US'), fn () => Speech::stop(' ')] as $invalid) {
    try {
        $invalid();
        throw new LogicException('Malformed input accepted.');
    } catch (InvalidArgumentException) {
        check(count($calls) === 3, 'Malformed input reached the bridge.');
    }
}

foreach ([false, 'invalid', '{"id":"stale"}', '{"status":"error","message":"Unavailable"}'] as $reply) {
    try {
        Speech::start();
        throw new LogicException('Unacknowledged start returned a live ID.');
    } catch (RuntimeException) {
    }
}

$manifest = json_decode(file_get_contents(__DIR__.'/../nativephp.json'), true, flags: JSON_THROW_ON_ERROR);
foreach ([
    PartialTranscript::class => ['text' => 'lights'],
    FinalTranscript::class => ['text' => 'lights off'],
    SpeechFailed::class => ['code' => 'no_speech', 'message' => 'Try again.'],
] as $class => $data) {
    $payload = ['id' => $first] + $data;
    $event = new $class(...$payload);
    check(in_array($class, $manifest['events'], true) && $event instanceof DispatchableFromNative
        && get_object_vars($event) === $payload, "Invalid event: {$class}");
}

echo "Speech contract passed.\n";
