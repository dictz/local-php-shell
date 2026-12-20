<?php
declare(strict_types=1);

$docRoot = realpath($_SERVER['DOCUMENT_ROOT'] ?? getcwd());
$rawPath = parse_url($_SERVER['REQUEST_URI'] ?? '/', PHP_URL_PATH);
$path = is_string($rawPath) ? rawurldecode($rawPath) : '/';

if ($docRoot === false || str_contains($path, "\0") || preg_match('#(^|/)\.\.(/|$)#', $path)) {
    http_response_code(403);
    exit('Forbidden');
}

$baseName = strtolower(basename($path));
if (in_array($baseName, ['app.ini', 'php.ini', 'router.php'], true) || str_starts_with($baseName, '.')) {
    http_response_code(403);
    exit('Forbidden');
}

$candidate = realpath($docRoot . DIRECTORY_SEPARATOR . ltrim($path, '/'));
if ($candidate !== false && is_file($candidate)) {
    if ($candidate !== $docRoot && !str_starts_with($candidate, $docRoot . DIRECTORY_SEPARATOR)) {
        http_response_code(403);
        exit('Forbidden');
    }
    return false;
}

http_response_code(404);
echo 'Not Found';
