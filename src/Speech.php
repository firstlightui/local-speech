<?php

namespace FirstlightUI\Speech;

use InvalidArgumentException;
use RuntimeException;

final class Speech
{
    public function start(?string $locale = null): string
    {
        if ($locale !== null && ! preg_match('/^[a-z]{2,3}(?:-[a-z0-9]{2,8})*$/iD', $locale)) {
            throw new InvalidArgumentException('Use a language tag such as en-AU.');
        }

        $id = bin2hex(random_bytes(16));
        $this->call('Speech.Start', $locale === null ? ['id' => $id] : compact('id', 'locale'));

        return $id;
    }

    public function stop(string $id): void
    {
        if (trim($id) === '') {
            throw new InvalidArgumentException('A speech session ID is required.');
        }

        $this->call('Speech.Stop', compact('id'));
    }

    private function call(string $method, array $parameters): void
    {
        if (! function_exists('nativephp_call')) {
            throw new RuntimeException('Speech requires the NativePHP Mobile runtime.');
        }

        $raw = nativephp_call($method, json_encode($parameters, JSON_THROW_ON_ERROR));
        $response = is_string($raw) ? json_decode($raw, true) : null;
        if (($response['status'] ?? null) === 'error' || ($response['id'] ?? null) !== $parameters['id']) {
            throw new RuntimeException($response['message'] ?? "{$method} was not acknowledged.");
        }
    }
}
