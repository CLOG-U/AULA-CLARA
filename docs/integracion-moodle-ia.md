# Plan de integración de Moodle e IA

## Parte 1 · Cuenta y consulta

- Desplegar un backend HTTPS en Render con PostgreSQL para las cuentas y sesiones de integración. Mantener Room como almacenamiento de la agenda en Android.
- Desde **Ajustes → Moodle**, crear o iniciar una cuenta de integración vinculada al correo de la agenda local. Cada cuenta tiene su sesión de servidor.
- Consultar Moodle con el MCP mediante una conexión individual. El piloto usa las credenciales de Moodle durante la consulta y las descarta al finalizar. La institución se configura en el servidor.
- Consultar todas las tareas pendientes de los cursos visibles según el alcance del MCP. Probar el aislamiento de dos cuentas, credenciales incorrectas, una consulta parcial y un resultado con más de tres tareas. Consultar e importar tareas no requiere consumir créditos de IA.
- Revisar el flujo en un dispositivo virtual mediante Android Studio antes de pasar al teléfono físico.

## Parte 2 · Importación y chat

- Exponer materias con su ID de Moodle. Mostrar materias y tareas para que el estudiante elija cuáles incorporar. Reutilizar los IDs para actualizar sin duplicados.
- Mostrar consigna, rúbrica y anexos en el detalle. Resolver prórrogas y fechas sin zona horaria antes de programar recordatorios.
- Integrar la API de IA en el backend y guardar la clave en Render. Ofrecer **Obtener recomendaciones** y **Generar con IA**, con un tutor por tarea importada, borrador revisable y visualización de PDF o descarga de DOCX.
- Permitir la generación con IA en hasta **tres tareas distintas por cuenta** durante el piloto. Guardar la cuota en PostgreSQL y reservar el cupo de forma atómica antes de llamar al proveedor. Mostrar los cupos restantes en Android. Aplicar también un presupuesto de mensajes y tokens por cuenta y por tarea, que cubra las recomendaciones y los refinamientos. El piloto comienza sin renovación automática de la cuota.
- Dar al tutor la consigna y la rúbrica de la tarea elegida. Guiar con explicaciones, preguntas, retroalimentación y borradores relacionados con esa consigna. El backend solo acepta solicitudes asociadas a una tarea a la que el estudiante tiene acceso. Las peticiones ajenas a esa actividad, como crear una web por encargo, se rechazan. Si Moodle sí pide una web, el tutor puede orientar sobre esa entrega dentro del mismo presupuesto.

## Parte 3 · Entrega

- Elegir un archivo y confirmar la tarea y la versión antes de subirlo. Consultar el estado después de subir y mostrar si quedó como borrador o enviado.
- Validar con una actividad de prueba los tipos de archivo, las prórrogas y los casos en que Moodle exige enviar para calificar o aceptar una declaración. Presentar el paso pendiente en Moodle cuando el campus lo requiera.
- Repetir el recorrido completo en el emulador y, cuando esté disponible, en un teléfono real.

## Comprobar la clave de OpenAI

1. En **Render → aula-clara-api → Environment**, guardar la clave como `AI_API_KEY`. El modelo predeterminado es `gpt-6-luna`. Para elegir otro modelo habilitado en el proyecto, definir `AI_MODEL` en el mismo servicio.
2. Guardar los cambios y volver a desplegar. El backend consulta el modelo una vez al arrancar, sin generar texto. En `/health/ai`, `available` confirma acceso al modelo, `missing_key` indica que falta la variable e `invalid_key`, `access_denied` o `model_unavailable` indican qué revisar en OpenAI.

La comprobación valida la clave y el acceso antes de incorporar el tutor y aplicar los cupos de generación.

## Preparar y verificar la parte 1

El Blueprint [render.yaml](../render.yaml) define un servicio web Docker y PostgreSQL en Render. El servicio usa el commit fijado del MCP e instala Chromium en la imagen. El piloto usa el plan gratuito y la instancia ULEAM indicada en el instalador del MCP. Para otra institución se cambia `MOODLE_URL` y, si corresponde, `MOODLE_TIMEZONE` en Render. La base gratuita de Render tiene vencimiento y el servicio web puede suspenderse tras un periodo sin tráfico. Para el piloto se debe usar una cuenta de prueba autorizada por la institución.

Para ejecutar el mismo backend en la computadora donde corre Android Studio, desde el directorio `backend`:

```bash
uv sync --locked
uv run playwright install chromium
DATABASE_URL=sqlite:///./aula-clara.db MOODLE_URL=https://aulavirtualmoodle.uleam.edu.ec \
  uv run uvicorn aulaclara.api:render_app --factory --host 127.0.0.1 --port 8000
```

1. En Android Studio, abrir el repositorio y ejecutar `app` con la variante `debug` en un dispositivo virtual Android API 26 o posterior. La dirección predeterminada es `https://aula-clara-api.onrender.com`.
2. Para probar el servidor local desde el emulador, añadir `AULA_CLARA_API_URL=http://10.0.2.2:8000` a `local.properties` y sincronizar Gradle. Para el teléfono se usa la dirección HTTPS de Render.
3. Ingresar a la agenda y elegir **Ajustes → Moodle → Crear cuenta de integración**. Crear una contraseña de Aula Clara de al menos 12 caracteres. La sesión remota se conserva en memoria mientras se usa la app y vence en el servidor tras 12 horas. La sesión de Room conserva su flujo local.
4. Ingresar el usuario y la contraseña de la cuenta de prueba de Moodle. Verificar las tareas en **Consultar tareas**. Si Microsoft solicita verificación adicional, el piloto informa que no pudo completar el acceso. La consulta usa un proceso MCP aislado y descarta las credenciales y archivos temporales al finalizar.
5. Cerrar la sesión de integración y probar otra cuenta. Para verificar el servidor sin Moodle real, ejecutar `uv run --locked pytest -q` desde `backend`.

Para ejecutar la prueba instrumentada `moodleAccountCanSeeAllPendingTasks` desde Android Studio, levantar el servidor simulado en lugar del comando anterior y conservar la URL local del paso 2. La prueba crea sus cuentas y verifica que la app muestra las cuatro tareas de prueba.

```bash
DATABASE_URL=sqlite:///./aula-clara-emulator.db \
  uv run --locked python -m uvicorn emulator_fixture:app --app-dir tests --port 8000
```
