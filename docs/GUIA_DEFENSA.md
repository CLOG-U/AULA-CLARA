# Sustentaci�n de Aula Clara - Etapa 4

## Explicaci�n breve

Aula Clara organiza entregas por materia, tipo, fecha y prioridad. La aplicaci�n usa MVVM: Compose muestra estado, los ViewModels procesan acciones y AgendaRepository abstrae SQLite con Room. El repositorio es la fuente �nica de verdad.

## Mostrar el c�digo

1. data/local/AgendaDatabase.kt: cinco tablas, claves for�neas, DAO y lectura reactiva con Flow.
2. data/RoomAgendaRepository.kt: validaci�n, transacciones, Dispatchers.IO y StateFlow compartido.
3. di/AulaClaraApplication.kt: una instancia de repositorio para todos los ViewModels.
4. ui/AgendaViewModels.kt y EditorViewModels.kt: estado de pantalla, viewModelScope y acciones.
5. reminders/AgendaReminders.kt: planificaci�n persistente con WorkManager y notificaciones locales.

## Demostraci�n

Crear una cuenta y una materia; registrar, editar y completar una entrega. Cerrar y reabrir la aplicaci�n para comprobar persistencia. Cerrar sesi�n y entrar con otra cuenta para comprobar aislamiento. Volver a la primera cuenta y comprobar que conserva sus datos. Probar filtros, tema y protecci�n al borrar materias vinculadas.

Los avisos se habilitan con permiso de Android. Para comprobar la programaci�n se usa una entrega a m�s de 24 horas y Background Task Inspector. WorkManager no garantiza una alarma exacta; Android puede retrasar el trabajo.

## Preguntas frecuentes

**�Qu� cambi� desde la etapa 3?** El repositorio en memoria se sustituy� por Room. Las transacciones guardan datos reales en disco y el estado de interfaz sigue deriv�ndose del repositorio.

**�Por qu� Room?** Permite usar la agenda sin internet, conservar datos y evitar depender de un servicio remoto. No hay claves de API que configurar.

**�C�mo se protege la interfaz?** Cada operaci�n de datos y el c�lculo de credenciales se ejecutan en IO. El ViewModel usa viewModelScope, y Compose recoge StateFlow respetando el ciclo de vida.

**�C�mo se protegen los datos?** Cuentas separadas, consultas parametrizadas, comprobaci�n de pertenencia, claves for�neas, contrase�as con sal y PBKDF2, backup desactivado y sin secretos de servicios externos.

**�Se pierde la agenda al cerrar sesi�n?** No. Solo se desactiva la sesi�n. Los datos siguen en SQLite para el siguiente acceso.

**�El acceso usa un servidor?** No. Verifica una cuenta local a la instalaci�n. No hay sincronizaci�n remota ni recuperaci�n de contrase�a.

**�Qu� se prob�?** Consultar el workflow del commit: compila el APK y ejecuta las pruebas de reglas, Room en disco y recorridos Compose con capturas. Las pruebas instrumentadas y la entrega de notificaciones requieren un dispositivo o emulador.

El Word y PDF se entregan fuera del repositorio. Cada estudiante debe registrar sus propias contribuciones, conocer el proyecto y subir personalmente el Word a Moodle.

