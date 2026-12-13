-- Ejecuta en el editor SQL de Neon sobre la rama y base que quieras comprobar.
SELECT current_database() AS base, to_regclass('public.flyway_schema_history') AS historial;

SELECT table_name, column_name, data_type, character_maximum_length, is_nullable
FROM information_schema.columns
WHERE table_schema = 'public'
ORDER BY table_name, ordinal_position;

-- Ejecuta esta consulta solo si existe public.users con la columna email.
SELECT count(*) AS grupos_de_correos_duplicados
FROM (
    SELECT lower(email) FROM public.users
    GROUP BY lower(email) HAVING count(*) > 1
) AS duplicados;
