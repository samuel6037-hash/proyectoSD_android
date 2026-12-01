# ProyectoSD Android — base inicial

Esta carpeta contiene una primera base independiente para Android. No modifica ni incluye el ejecutable de Windows.

## Qué hace esta primera versión

- Muestra una interfaz Android inspirada en la interfaz HTML del ProyectoSD para Windows.
- Pide al usuario que elija una carpeta mediante el selector oficial de Android.
- Solicita y conserva únicamente permiso de **lectura** sobre la carpeta elegida.
- Recorre las subcarpetas y clasifica archivos PDF, imágenes, vídeos y audio usando las mismas extensiones de la versión Windows.
- Muestra recuentos por categoría y permite listar y buscar archivos por nombre o ruta.
- Abre imágenes y formatos multimedia habituales en un visor WebView; deriva los PDF y algunos formatos de vídeo a una aplicación externa.

## Qué todavía no está terminado

- Reproducción AVI integrada con LibVLC.
- Visor PDF integrado.
- Reproductor dedicado para todos los formatos de vídeo y audio.
- Detección automática de retirada o sustitución de tarjeta.
- Expulsión segura: Android no ofrece la misma operación PnP que Windows.
- Pruebas en un teléfono físico y validación con tarjetas SD reales.

## Acceso a la tarjeta SD

La aplicación usa `ACTION_OPEN_DOCUMENT_TREE` y conserva el permiso persistente de lectura. Android 11 o posterior puede bloquear la selección de la raíz de ciertos volúmenes SD. Si el selector no permite escoger la raíz, se podrá elegir una carpeta accesible; debemos comprobar el comportamiento en el teléfono de destino.

## Compilación automática

El workflow `.github/workflows/android.yml` compila `app-debug.apk` al subir cambios a `main`/`master` o al ejecutar manualmente la acción. El APK queda publicado como artefacto de GitHub Actions durante 14 días.

No se incluye `gradlew`; GitHub Actions instala Gradle 9.6.0 en el runner y ejecuta `gradle assembleDebug`.

## Identificadores

- Paquete Android: `com.glichtroll.proyectosd`
- Versión inicial: `0.1.0`
- SDK mínimo: Android 6.0 (API 23)
- SDK de compilación: API 37

## Seguridad

La aplicación no declara permisos generales de almacenamiento y no solicita permiso de escritura. El acceso a los archivos queda limitado a la carpeta concreta que el usuario autoriza en el selector del sistema.
