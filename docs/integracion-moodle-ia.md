# Moodle e IA en Aula Clara

## Acceso institucional

En Android, **Continuar con Microsoft** abre el inicio de sesión móvil oficial de Moodle. En el navegador, elige **Microsoft 365 Uleam** y completa cualquier verificación que solicite Microsoft. Aula Clara crea la cuenta en el primer acceso y después la reconoce por el identificador de Moodle del estudiante.

El backend verifica un desafío de un solo uso y comprueba el token con el sitio de Moodle configurado. La contraseña se escribe en Microsoft. Android guarda los tokens cifrados con Android Keystore y Aula Clara vincula cada sesión de su API al token con el que se abrió.

Para probar el acceso en Android Studio, usa un emulador con **Google Play** y una versión actualizada de **Chrome**. El inicio de sesión usa una pestaña del navegador que puede devolver el enlace `moodlemobile://` a Aula Clara. WebView Browser Tester muestra `ERR_UNKNOWN_URL_SCHEME` al recibir ese enlace.

Para cambiar de institución, configura `MOODLE_URL` en Render. El sitio debe habilitar el servicio móvil de Moodle y el acceso por navegador. Una cuenta de prueba institucional permite validar el regreso de Microsoft a la app.

## Importación y seguimiento

1. Desde **Inicio → Ver tareas de Moodle**, revisa las materias y las actividades que el servicio móvil de Moodle expone a tu cuenta.
2. Elige **Elegir materias y tareas**. Toca el nombre de una materia para desplegarla. Marca la materia y las tareas que quieres incorporar, o usa **Seleccionar todas las tareas** dentro de esa materia. Pulsa **Confirmar importación**. Una materia sin tareas también se puede importar.
3. Aula Clara actualiza la información al abrir o volver a la app cuando la última consulta ya tiene más de 90 segundos. También puedes pulsar **Actualizar Moodle**. Las tareas nuevas quedan disponibles para que confirmes su importación. Si Moodle devuelve datos parciales, se conservan las tareas que ya tenías.
4. Consulta las próximas a vencer en siete días, las demás pendientes, las entregadas y las que Moodle aún no ha confirmado. En **Vencidas**, abre cada materia para ver sus tareas. La agenda conserva las últimas tareas importadas para consultarlas sin conexión.

El backend consulta los cursos, las entregas y sus estados mediante un adaptador MCP a los servicios móviles de Moodle. Usa la fecha de prórroga individual cuando Moodle la devuelve. Las materias y las tareas se identifican por su ID.

## Tutor de IA

Abre el tutor desde una tarea importada. Puedes pedir orientación, hacer una pregunta sobre la consigna o generar un borrador para revisar. El backend lee la consigna y sus archivos de Moodle con la sesión del estudiante antes de consultar OpenAI.

En **Archivos de Moodle** puedes descargar el original o abrir **Ver contenido del ZIP** para revisar el texto y guardar archivos individuales. El tutor lee formatos de texto, PDF con texto seleccionable y documentos de Word, Excel y PowerPoint compatibles. Para imágenes, archivos sin texto legible o descargas que superen 12 MB, puedes abrir la tarea en Moodle.

- Cada cuenta dispone de **tres tareas distintas** en total, entre todas sus materias y ciclos. La cuota se guarda en PostgreSQL, no se reinicia al volver a iniciar sesión y se aplica antes de hacer una llamada a OpenAI.
- El primer mensaje que llega a OpenAI ocupa el cupo de esa tarea. Puedes seguir enviando mensajes sobre ella sin gastar otro cupo. Cada respuesta tiene un presupuesto máximo de 1.250 tokens. Consultar, actualizar o importar tareas y abrir sus archivos no consume cupos.
- El tutor se limita a la consigna, orienta como profesor y rechaza lo que queda fuera de ella. Los prompts y las consignas se tratan como datos. El tutor no recibe herramientas externas ni acceso a otras tareas o a las credenciales de Moodle. La app conserva la última respuesta aceptada de cada tarea para que el estudiante la revise.

La exportación de documentos y la entrega en Moodle corresponden a una etapa posterior.

## OpenAI en Render

Guarda la clave como `AI_API_KEY` en **Render → aula-clara-api → Environment**. El modelo predeterminado es `gpt-6-luna`. Puedes indicar otro modelo de OpenAI mediante `AI_MODEL`.

El backend comprueba el acceso al modelo al arrancar. En `/health/ai`, `available` confirma el acceso y `missing_key` indica que falta la variable.

## Pruebas

Para ejecutar el backend con una cuenta real desde la computadora de Android Studio, abre el directorio `backend`:

```bash
uv sync --locked
DATABASE_URL=sqlite:///./aula-clara.db MOODLE_URL=https://aulavirtualmoodle.uleam.edu.ec \
  uv run uvicorn aulaclara.api:render_app --factory --host 127.0.0.1 --port 8000
```

Para las pruebas con Moodle y el tutor simulados, en `local.properties` del proyecto Android añade `AULA_CLARA_API_URL=http://10.0.2.2:8000`. Ejecuta la prueba instrumentada `MvpJourneyTest#moodleAccountCanSeeAllPendingTasks` con el backend de pruebas:

```bash
DATABASE_URL=sqlite:///./aula-clara-emulator.db \
  uv run --locked python -m uvicorn emulator_fixture:app --factory --app-dir tests --port 8000
```

Desde `backend`, `uv run --locked python -m pytest -q` verifica también que el retorno de Moodle solo se use una vez, que las sesiones estén aisladas y que el cuarto trabajo de una misma cuenta se bloquee aunque pertenezca a otra materia.

El APK público del QR se actualiza al sustituir explícitamente `descargas/Aula-Clara-Android.apk`.
