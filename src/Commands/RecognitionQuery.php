<?php

namespace FirstlightUI\Speech\Commands;

use DOMDocument;
use DOMXPath;
use Native\Mobile\Plugins\Commands\NativePluginHookCommand;

// Mobile 4.10 merges permissions and application entries, but not root-level queries.
final class RecognitionQuery extends NativePluginHookCommand
{
    protected $signature = 'nativephp:speech:recognition-query';

    public function handle(): int
    {
        if (! $this->isAndroid()) {
            return self::SUCCESS;
        }

        $path = $this->buildPath().'/app/src/main/AndroidManifest.xml';
        $xml = new DOMDocument;
        if (! $xml->load($path, LIBXML_NONET)) {
            return self::FAILURE;
        }

        $xpath = new DOMXPath($xml);
        if ($xpath->evaluate('boolean(/manifest/queries/intent/action[@android:name="android.speech.RecognitionService"])')) {
            return self::SUCCESS;
        }

        $queries = $xpath->query('/manifest/queries')->item(0)
            ?? $xml->documentElement->appendChild($xml->createElement('queries'));
        $intent = $queries->appendChild($xml->createElement('intent'));
        $action = $intent->appendChild($xml->createElement('action'));
        $action->setAttributeNS('http://schemas.android.com/apk/res/android', 'android:name', 'android.speech.RecognitionService');

        return $xml->save($path) === false ? self::FAILURE : self::SUCCESS;
    }
}
