#!/bin/sh

set -o errexit
set -o nounset
set -o pipefail

function main {
	local scripts_dir

	scripts_dir=$(dirname "${0}")

	sh "${scripts_dir}/check_database_login.sh"

	if [[ ${DATABASE_ENGINE} == postgresql ]]
	then
		PGPASSWORD=iam psql \
			--dbname "${DATABASE_NAME}" \
			--file "${scripts_dir}/enable-audit-logging.sql" \
			--host 127.0.0.1 \
			--set ON_ERROR_STOP=1 \
			--username "${DATABASE_USERNAME}"
	fi
}

main