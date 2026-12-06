# Aula Clara - Etapa 4

Agenda acad�mica Android de Carlos Luis Ortiz Garc�a, para Desarrollo de Aplicaciones M�viles Nativas. Kotlin, Jetpack Compose, MVVM y persistencia SQLite con Room. Se conserva el repositorio original del proyecto.

## Ejecutar

Abrir con Android Studio, JDK 17, Android SDK 35 y un dispositivo API 26 o posterior. El SDK se configura en local.properties, excluido de Git. No se requieren API keys, servidor ni conexi�n a Internet para usar la app.

    ./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
    ./gradlew :app:connectedDebugAndroidTest

El workflow Android verification ejecuta compilaci�n, pruebas JVM con Room/Compose y Android Lint en cada push a main. Conserva APK de desarrollo, reportes y capturas reales de la interfaz como artefactos del run. El APK est� firmado para depuraci�n, no para Google Play.

## Funciones finales

- Crear cuenta local e iniciar sesi�n con correo y contrase�a. Las cuentas y sus agendas est�n separadas. Los correos ignoran may�sculas y espacios exteriores.
- Crear, consultar, editar, completar, reabrir y eliminar entregas, materias y tipos. No se pueden borrar cat�logos con entregas asociadas.
- Buscar por t�tulo, materia, tipo y notas; filtrar por estado y materia; ordenar por fecha, prioridad o t�tulo.
- Mantener agenda, sesi�n, tema, orden y avisos despu�s de cerrar o reiniciar la aplicaci�n. Cerrar sesi�n conserva los datos.
- Programar notificaciones locales aproximadamente 24 horas antes mediante WorkManager. Solo se programan pendientes cuyo aviso a�n est� en el futuro. Android 13+ requiere permiso; Android puede retrasar el trabajo por ahorro de bater�a. Completar, borrar, cambiar fecha, desactivar avisos o cerrar sesi�n cancela/reprograma los trabajos.
- Explorar una demostraci�n separada. Sus ejemplos se insertan en Room solo en su primera apertura; las modificaciones posteriores tambi�n se conservan. Las cuentas normales empiezan sin entregas ni materias, con tres tipos editables.

Las cuentas son locales a la instalaci�n: no hay identidad remota, sincronizaci�n entre dispositivos ni recuperaci�n de contrase�as. Desinstalar o borrar los datos elimina la base local. No se guardan contrase�as en texto: PBKDF2-HMAC-SHA256, sal aleatoria por cuenta y comparaci�n constante. El backup est� desactivado. El dispositivo debe contar con su propio bloqueo de pantalla.

## Arquitectura y r�brica

data/local/AgendaDatabase.kt define tablas, claves for�neas, DAO y consultas reactivas. RoomAgendaRepository valida las operaciones y es la �nica fuente para los ViewModels. di/AulaClaraApplication inyecta una instancia compartida. Ninguna pantalla ni ViewModel importa Room, SQL ni entidades de almacenamiento.

Todas las transacciones y el c�lculo de credenciales se delegan expl�citamente a Dispatchers.IO. Un mutex serializa las operaciones y la publicaci�n del estado; una transacci�n conserva la integridad de cada cambio. El Flow del DAO provoca la lectura de una instant�nea coherente, que el repositorio publica como StateFlow. Los ViewModels derivan el estado de pantalla y Compose lo recoge con collectAsStateWithLifecycle.

FakeAgendaRepository existe �nicamente en src/test, para pruebas de contrato. La aplicaci�n instalada usa Room. La base inicia en versi�n 1 y no emplea migraciones destructivas; cualquier cambio futuro del esquema requerir� una migraci�n expl�cita. Kapt exporta el esquema a app/schemas.

## Verificar la entrega

1. Crear una cuenta, una materia y una entrega. Editar y completar la entrega.
2. Cerrar y reabrir la app: deben conservarse la sesi�n y los cambios.
3. Cerrar sesi�n: otra cuenta no debe acceder a esa agenda. Volver a entrar con la contrase�a original.
4. Comprobar b�squeda, filtros, tema, orden y protecci�n de materias/tipos asociados.
5. Activar avisos con permiso de Android y una entrega a m�s de 24 horas. Verificar el trabajo programado con Background Task Inspector. La hora del aviso no es una alarma exacta.

Las pruebas Room abren una base real en disco, la cierran y la reabren; cubren CRUD, preferencias, autenticaci�n, aislamiento, duplicados, referencias, concurrencia y flujos. Las pruebas Compose capturan la app ejecutada con Android API 34 y renderizado Skia nativo. Las pruebas instrumentadas requieren un emulador o tel�fono y no se ejecutan en el workflow JVM.

Los archivos bajo docs/evidencias pertenecen a verificaciones hist�ricas de la etapa 2. Para la etapa 4, usar los reportes y capturas del workflow correspondiente al commit evaluado. El Word y PDF de entrega se proporcionan por separado y no se agregan al repositorio.

## Recursos

- https://developer.android.com/topic/architecture/data-layer
- https://developer.android.com/training/data-storage/room
- https://developer.android.com/training/data-storage/room/async-queries
- https://developer.android.com/develop/background-work/background-tasks/persistent

