databaseChangeLog = {


    changeSet(author: "djebeniani (generated)", id: "1796299101618-1") {
        dropForeignKeyConstraint(baseTableName: "tipp_dewey_decimal_classification", constraintName: "FK6if9ut9kn3xdlbumqp9xne3tg")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-2") {
        dropForeignKeyConstraint(baseTableName: "tipp_dewey_decimal_classification", constraintName: "FKcgq768wq64i4in27437mr1l7m")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-3") {
        dropForeignKeyConstraint(baseTableName: "title_instance_package_platform", constraintName: "FKkcfxhr2ip15bs2cnui2s9xq4u")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-4") {
        dropTable(tableName: "tipp_dewey_decimal_classification")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-5") {
        dropColumn(columnName: "tipp_access_end_date", tableName: "title_instance_package_platform")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-6") {
        dropColumn(columnName: "tipp_access_start_date", tableName: "title_instance_package_platform")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-7") {
        dropColumn(columnName: "tipp_last_change_ext", tableName: "title_instance_package_platform")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-8") {
        dropColumn(columnName: "tipp_open_access_rv_fk", tableName: "title_instance_package_platform")
    }

    changeSet(author: "djebeniani (generated)", id: "1796299101618-9") {
        dropColumn(columnName: "tipp_series", tableName: "title_instance_package_platform")
    }
}
