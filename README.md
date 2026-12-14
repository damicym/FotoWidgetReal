# FotoWidgetReal

App Android **gratis, liviana y transparente** para poner widgets con fotos al azar de tus álbumes en la pantalla de inicio. Sin anuncios, sin cuentas, sin internet: tus fotos nunca salen del celular. Probada en Xiaomi y Samsung.

## 🎬 Video promocional

[![Ver el video promocional](docs/promo_preview.jpg)](FotoWidgetReal_Promo.mp4)

▶️ [Abrir / descargar `FotoWidgetReal_Promo.mp4`](FotoWidgetReal_Promo.mp4)

## Qué hace
- Widgets en 4 tamaños (1×1, 2×2, 4×2, 4×4) con una foto al azar de uno o varios álbumes (nunca videos).
- Cambio automático de foto con el intervalo que elijas (opción de alinearlo al reloj).
- Al tocar el widget se abre el **visor propio**: deslizás en toda la pantalla, zoom con 2 dedos y acciones *Favorito en galería · Excluir · Aplicar a widget · Descargar · Compartir*. También podés abrir tu galería (Xiaomi, Samsung, Google Fotos) o elegir "Preguntar siempre".
- Excluir fotos a mano o **detectar repetidas** automáticamente, en secciones minimizables.
- Historial de las últimas 10 fotos, vista previa antes de guardar y filtros: Normal, Polaroid, 0.5x y 💀.
- Ahorro de batería: no rota fotos con el celular bloqueado y se actualiza al desbloquear.

## Instalación
1. Bajá `FotoWidgetReal.apk` de este repositorio e instalalo en tu celular (permitir "instalar apps de esta fuente").
2. Si Play Protect avisa por ser una app que no viene de Play Store, tocá **Más detalles → Instalar de todos modos**.
3. Para actualizar, instalá el APK nuevo encima: conserva tus widgets y configuración.

## Compilar
Requiere JDK 17, Android SDK 35 y Gradle 8.7.

```
gradle assembleRelease
```

Para firmar con tu propia llave, creá `keystore.properties` en la raíz (está en `.gitignore`):

```
storeFile=keystore/mi-llave.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Sin ese archivo, compila firmado con la llave de debug.

## Permisos
Solo lectura de fotos, reinicio del teléfono (para reprogramar widgets) y el pedido opcional de "Sin restricciones" de batería.

## Versión actual: 1.5
