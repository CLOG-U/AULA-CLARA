# Sustentación de Aula Clara - Etapa 4

## Explicación breve

Aula Clara organiza entregas por materia, tipo, fecha y prioridad. La aplicación usa MVVM: Compose muestra estado, los ViewModels procesan acciones y AgendaRepository abstrae SQLite con Room. El repositorio es la fuente única de verdad.

## Mostrar el código

1. data/local/AgendaDatabase.kt: cinco tablas, claves foráneas, DAO y lectura reactiva con Flow.
2. data/RoomAgendaRepository.kt: validación, transacciones, Dispatchers.IO y StateFlow compartido.
3. di/AulaClaraApplication.kt: una instancia de repositorio para todos los ViewModels.
4. ui/AgendaViewModels.kt y EditorViewModels.kt: estado de pantalla, viewModelScope y acciones.
5. reminders/AgendaReminders.kt: planificación persistente con WorkManager y notificaciones locales.

## Demostración

Crear una cuenta y una materia; registrar, editar y completar una entrega. Cerrar y reabrir la aplicación para comprobar persistencia. Cerrar sesión y entrar con otra cuenta para comprobar aislamiento. Volver a la primera cuenta y comprobar que conserva sus datos. Probar filtros, tema y protección al borrar materias vinculadas.

Los avisos se habilitan con permiso de Android. Para comprobar la programación se usa una entrega a más de 24 horas y Background Task Inspector. WorkManager no garantiza una alarma exacta; Android puede retrasar el trabajo.

## Preguntas frecuentes

**¿Qué cambió desde la etapa 3?** El repositorio en memoria se sustituyó por Room. Las transacciones guardan datos reales en disco y el estado de interfaz sigue derivándose del repositorio.

**¿Por qué Room?** Permite usar la agenda sin internet, conservar datos y evitar depender de un servicio remoto. No hay claves de API que configurar.

**¿Cómo se protege la interfaz?** Cada operación de datos y el cálculo de credenciales se ejecutan en IO. El ViewModel usa viewModelScope, y Compose recoge StateFlow respetando el ciclo de vida.

**¿Cómo se protegen los datos?** Cuentas separadas, consultas parametrizadas, comprobación de pertenencia, claves foráneas, contraseñas con sal y PBKDF2, backup desactivado y sin secretos de servicios externos.

**¿Se pierde la agenda al cerrar sesión?** No. Solo se desactiva la sesión. Los datos siguen en SQLite para el siguiente acceso.

**¿El acceso usa un servidor?** No. Verifica una cuenta local a la instalación. No hay sincronización remota ni recuperación de contraseña.

**¿Qué se probó?** Consultar el workflow del commit: compila el APK y ejecuta las pruebas de reglas, Room en disco y recorridos Compose con capturas. Las pruebas instrumentadas y la entrega de notificaciones requieren un dispositivo o emulador.

El Word y PDF se entregan fuera del repositorio. Cada estudiante debe registrar sus propias contribuciones, conocer el proyecto y subir personalmente el Word a Moodle.

