<g:set var="grailsApplication" bean="grailsApplication"/>

<g:set var="serverUrl"
       value="${grailsApplication.config.getProperty('serverUrl', String)}"/>

<table>
    <thead>
    <tr>
        <th>#</th>
        <th>Description</th>
        <th>Package</th>
        <th>Provider</th>
        <th>Curatory Group</th>
        <th>Start Time</th>
        <th>End Time</th>
    </tr>
    </thead>

    <tbody>

    <g:each in="${autoUpdates}" var="autoUpdate" status="i">
        <tr>
            <td>
                ${i + 1}
            </td>

            <td>
                ${autoUpdate.description}

                <br><br>

                <a href="${serverUrl}resource/show/${autoUpdate.getOID()}">
                    View Update Job
                </a>
            </td>

            <td>
                ${autoUpdate.pkg.name}

                <br><br>

                <a href="${serverUrl}resource/show/${autoUpdate.pkg.getOID()}">
                    View Package
                </a>
            </td>

            <td>
                ${autoUpdate.pkg.provider?.name}
            </td>

            <td>
                <g:each in="${autoUpdate.pkg.curatoryGroups}"
                        var="curatoryGroupPackage">

                    ${curatoryGroupPackage.curatoryGroup?.name}

                    <br>

                </g:each>
            </td>

            <td>
                <g:formatDate date="${autoUpdate.startTime}"
                              format="dd.MM.yyyy HH:mm:ss"/>
            </td>

            <td>
                <g:formatDate date="${autoUpdate.endTime}"
                              format="dd.MM.yyyy HH:mm:ss"/>
            </td>
        </tr>
    </g:each>

    </tbody>
</table>