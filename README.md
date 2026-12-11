# Aula Clara - Etapa 4

Agenda académica Android de Carlos Luis Ortiz García, para Desarrollo de Aplicaciones Móviles Nativas. Kotlin, Jetpack Compose, MVVM y persistencia SQLite con Room. Se conserva el repositorio original del proyecto.

Aula Clara permite entrar con Microsoft 365 de ULEAM mediante Moodle, elegir materias y tareas para importar y trabajar con un tutor de IA por tarea. Consulta la [guía de Moodle e IA](docs/integracion-moodle-ia.md).

## Ejecutar

Abrir con Android Studio, JDK 17, Android SDK 36 y un dispositivo API 26 o posterior. El SDK se configura en local.properties, excluido de Git. La agenda local funciona sin conexión. La consulta de Moodle usa el backend HTTPS de Aula Clara.

    ./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
    ./gradlew :app:connectedDebugAndroidTest

El workflow Android verification ejecuta compilación, pruebas JVM con Room/Compose y Android Lint en cada push a main. Conserva APK de desarrollo, reportes y capturas reales de la interfaz como artefactos del run. El APK está firmado para depuración, no para Google Play.

## Funciones finales

- Iniciar sesión por Moodle con Microsoft 365 Uleam. Aula Clara crea la cuenta al primer acceso y separa la agenda de cada estudiante.
- Crear, consultar, editar, completar, reabrir y eliminar entregas, materias y tipos. No se pueden borrar catálogos con entregas asociadas.
- Buscar por título, materia, tipo y notas; filtrar por estado y materia; ordenar por fecha, prioridad o título.
- Mantener agenda, sesión, tema, orden y avisos después de cerrar o reiniciar la aplicación. Cerrar sesión conserva los datos.
- Programar notificaciones locales aproximadamente 24 horas antes mediante WorkManager. Solo se programan pendientes cuyo aviso aún está en el futuro. Android 13+ requiere permiso; Android puede retrasar el trabajo por ahorro de batería. Completar, borrar, cambiar fecha, desactivar avisos o cerrar sesión cancela/reprograma los trabajos.
- Importar materias y tareas de Moodle, consultar próximos vencimientos y usar el tutor en hasta tres tareas distintas por cuenta.

La agenda se guarda en el dispositivo. Los tokens institucionales se cifran con Android Keystore. La cuenta institucional puede recuperar la agenda local previa cuando coincide el correo confirmado por Moodle. Desinstalar o borrar los datos elimina la base del dispositivo.

## Arquitectura y rúbrica

data/local/AgendaDatabase.kt define tablas, claves foráneas, DAO y consultas reactivas. RoomAgendaRepository valida las operaciones y es la única fuente para los ViewModels. di/AulaClaraApplication inyecta una instancia compartida. Ninguna pantalla ni ViewModel importa Room, SQL ni entidades de almacenamiento.

Todas las transacciones y el cálculo de credenciales se delegan explícitamente a Dispatchers.IO. Un mutex serializa las operaciones y la publicación del estado; una transacción conserva la integridad de cada cambio. El Flow del DAO provoca la lectura de una instantánea coherente, que el repositorio publica como StateFlow. Los ViewModels derivan el estado de pantalla y Compose lo recoge con collectAsStateWithLifecycle.

FakeAgendaRepository existe únicamente en src/test, para pruebas de contrato. La aplicación instalada usa Room. La migración de Room a la versión 2 conserva las agendas existentes y desvincula la sesión histórica de demostración. Kapt exporta el esquema a app/schemas.

## Verificar la entrega

1. Continuar con Microsoft desde Moodle. Crear una materia y una entrega. Editar y completar la entrega.
2. Cerrar y reabrir la app: deben conservarse la sesión y los cambios.
3. Cerrar sesión: otra cuenta no debe acceder a esa agenda. Volver a entrar con la misma cuenta institucional.
4. Comprobar búsqueda, filtros, tema, orden y protección de materias/tipos asociados.
5. Activar avisos con permiso de Android y una entrega a más de 24 horas. Verificar el trabajo programado con Background Task Inspector. La hora del aviso no es una alarma exacta.

Las pruebas Room abren una base real en disco, la cierran y la reabren; cubren CRUD, preferencias, autenticación, aislamiento, duplicados, referencias, concurrencia y flujos. Las pruebas Compose capturan la app ejecutada con Android API 34 y renderizado Skia nativo. La prueba instrumentada de acceso, importación y tutoría usa un emulador en GitHub Actions y un backend simulado.

Los archivos bajo docs/evidencias pertenecen a verificaciones históricas de la etapa 2. Para la etapa 4, usar los reportes y capturas del workflow correspondiente al commit evaluado. El Word y PDF de entrega se proporcionan por separado y no se agregan al repositorio.

## Recursos

- https://developer.android.com/topic/architecture/data-layer
- https://developer.android.com/training/data-storage/room
- https://developer.android.com/training/data-storage/room/async-queries
- https://developer.android.com/develop/background-work/background-tasks/persistent

